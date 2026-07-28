package com.empresa.pat.c.jfrog.cycle.migration;

import com.empresa.pat.c.jfrog.cycle.config.MigrationConfig;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

/**
 * Clase para migrar imágenes Docker desde JFrog on-premise a JFrog SaaS usando REST API.
 * No requiere Docker/Podman instalado localmente.
 */
public class DockerImageMigrator {
    
    private static final Logger logger = LoggerFactory.getLogger(DockerImageMigrator.class);
    
    private final MigrationConfig config;
    private final Path progressFile;
    private final Map<String, Integer> progressMap;
    
    public DockerImageMigrator(MigrationConfig config) {
        this.config = config;
        this.progressFile = config.getProgressFile();
        this.progressMap = loadProgress();
    }
    
    /**
     * Carga el progreso anterior desde el archivo JSON
     */
    private Map<String, Integer> loadProgress() {
        Map<String, Integer> map = new ConcurrentHashMap<>();
        try {
            if (Files.exists(progressFile)) {
                String content = Files.readString(progressFile);
                if (!content.trim().isEmpty()) {
                    SimpleJsonParser parser = new SimpleJsonParser();
                    map = parser.parse(content);
                    logger.info("Progreso cargado desde archivo: {} entries", map.size());
                }
            }
        } catch (Exception e) {
            logger.warn("No se pudo cargar el progreso anterior: {}", e.getMessage());
        }
        return map;
    }
    
    /**
     * Guarda el progreso actual en el archivo JSON
     */
    private void saveProgress() {
        try {
            Files.createDirectories(progressFile.getParent());
            SimpleJsonSerializer serializer = new SimpleJsonSerializer();
            String content = serializer.serialize(progressMap);
            Files.writeString(progressFile, content);
        } catch (Exception e) {
            logger.error("Error al guardar el progreso: {}", e.getMessage());
        }
    }
    
    /**
     * Lee el CSV y procesa las imágenes Docker
     */
    public void migrateDockerImages(String csvFilePath) throws IOException, InterruptedException {
        Path csvFile = Paths.get(csvFilePath);
        
        if (!Files.exists(csvFile)) {
            throw new FileNotFoundException("El archivo CSV no existe: " + csvFilePath);
        }
        
        logger.info("Leyendo archivo CSV: {}", csvFile);
        
        try (Reader reader = Files.newBufferedReader(csvFile);
             CSVParser csvParser = new CSVParser(reader, CSVFormat.DEFAULT
                 .builder()
                 .setHeader()
                 .setSkipHeaderRecord(true)
                 .build())) {
            
            List<CSVRecord> records = csvParser.getRecords();
            logger.info("Total de imágenes Docker en CSV: {}", records.size());
            
            // Filtrar los que ya han sido procesados
            List<CSVRecord> toProcess = records.stream()
                .filter(record -> {
                    String imageKey = record.get("imageName") + ":" + record.get("tag");
                    return !progressMap.containsKey(imageKey) || 
                           progressMap.get(imageKey) < 100;
                })
                .collect(Collectors.toList());
                
            logger.info("Imágenes Docker pendientes de procesar: {}", toProcess.size());
            
            if (config.isParallelExecution()) {
                migrateImagesParallel(toProcess);
            } else {
                migrateImagesSequential(toProcess);
            }
            
            logger.info("Migración de imágenes Docker completada");
        }
    }
    
    /**
     * Migración secuencial (para depuración)
     */
    private void migrateImagesSequential(List<CSVRecord> records) {
        for (CSVRecord record : records) {
            try {
                processDockerImage(record);
            } catch (IOException | InterruptedException e) {
                logger.error("Error al procesar imagen: {}", e.getMessage(), e);
            }
            saveProgress();
        }
    }
    
    /**
     * Migración en paralelo usando ExecutorService
     */
    private void migrateImagesParallel(List<CSVRecord> records) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(config.getParallelThreads());
        CountDownLatch latch = new CountDownLatch(records.size());
        
        for (CSVRecord record : records) {
            executor.submit(() -> {
                try {
                    processDockerImage(record);
                } catch (IOException | InterruptedException e) {
                    logger.error("Error al procesar imagen: {}", e.getMessage(), e);
                } finally {
                    latch.countDown();
                }
            });
        }
        
        latch.await();
        executor.shutdown();
        if (!executor.awaitTermination(60, TimeUnit.SECONDS)) {
            executor.shutdownNow();
        }
    }
    
    /**
     * Procesa una única imagen Docker
     */
    private void processDockerImage(CSVRecord record) throws IOException, InterruptedException {
        String repository = record.get("repository");
        String containerFolder = record.get("containerFolder");
        String imageName = record.get("imageName");
        String tag = record.get("tag");
        String onPremiseUrl = record.get("onPremiseUrl");
        
        String imageKey = imageName + ":" + tag;
        
        try {
            logger.info("Procesando imagen: {}", imageKey);
            
            // Construir nombres de repositorio
            String sourceRepo = repository + "/" + containerFolder;
            String destRepo = repository + "/" + containerFolder;
            
            // Descargar imagen desde on-premise y subir a SaaS
            boolean migrated = migrateImageUsingRestApi(onPremiseUrl, sourceRepo, imageName, tag,
                config.getSaasUrl(), destRepo, 
                config.getOnPremiseUsername(), config.getOnPremiseApiKey(),
                config.getSaasUsername(), config.getSaasApiKey());
            
            if (!migrated) {
                logger.error("No se pudo migrar la imagen: {}", imageKey);
                progressMap.put(imageKey, -1);
                return;
            }
            
            logger.info("Imagen migrada exitosamente: {}", imageKey);
            
            // Marcar como completado
            progressMap.put(imageKey, 100);
            
        } catch (Exception e) {
            logger.error("Error al procesar imagen {}: {}", imageKey, e.getMessage(), e);
            progressMap.put(imageKey, -1);
        }
    }
    
    /**
     * Migración de imagen usando REST API directa
     */
    private boolean migrateImageUsingRestApi(String sourceUrl, String sourceRepo, String imageName, String tag,
                                             String destUrl, String destRepo,
                                             String sourceUser, String sourceKey,
                                             String destUser, String destKey) throws IOException, InterruptedException {
        
        HttpClient sourceClient = createHttpClient(sourceUrl);
        HttpClient destClient = createHttpClient(destUrl);
        
        // 1. Obtener el digest del manifest
        String manifestUrl = String.format("%s/artifactory/docker/%s/v2/%s/manifests/%s", 
            sourceUrl, sourceRepo, imageName, tag);
        
        HttpRequest manifestRequest = HttpRequest.newBuilder()
            .GET()
            .uri(URI.create(manifestUrl))
            .header("Authorization", "Basic " + base64Encode(sourceUser + ":" + sourceKey))
            .header("Accept", "application/vnd.docker.distribution.manifest.v2+json")
            .build();
        
        HttpResponse<byte[]> manifestResponse = sourceClient.send(manifestRequest, HttpResponse.BodyHandlers.ofByteArray());
        
        if (manifestResponse.statusCode() != 200) {
            logger.error("Error obteniendo manifest. Status: {}", manifestResponse.statusCode());
            return false;
        }
        
        String manifestContent = new String(manifestResponse.body());
        logger.info("Manifest descargado: {}", manifestContent.substring(0, Math.min(200, manifestContent.length())) + "...");
        
        // 2. Obtener el digest del manifest
        String digest = extractDigestFromManifest(manifestResponse);
        if (digest == null) {
            logger.error("No se pudo extraer el digest del manifest");
            return false;
        }
        logger.info("Digest del manifest: {}", digest);
        
        // 3. Descargar el manifest del source
        String sourceManifestUrl = String.format("%s/artifactory/docker/%s/v2/%s/manifests/%s", 
            sourceUrl, sourceRepo, imageName, tag);
        HttpRequest sourceManifestRequest = HttpRequest.newBuilder()
            .GET()
            .uri(URI.create(sourceManifestUrl))
            .header("Authorization", "Basic " + base64Encode(sourceUser + ":" + sourceKey))
            .build();
        HttpResponse<byte[]> sourceManifestResponse = sourceClient.send(sourceManifestRequest, HttpResponse.BodyHandlers.ofByteArray());
        
        if (sourceManifestResponse.statusCode() != 200) {
            logger.error("Error descargando manifest del source. Status: {}", sourceManifestResponse.statusCode());
            return false;
        }
        
        // 4. Subir el manifest al destination
        String destManifestUrl = String.format("%s/artifactory/docker/%s/v2/%s/manifests/%s", 
            destUrl, destRepo, imageName, tag);
        HttpRequest destManifestRequest = HttpRequest.newBuilder()
            .uri(URI.create(destManifestUrl))
            .header("Authorization", "Basic " + base64Encode(destUser + ":" + destKey))
            .header("Content-Type", "application/vnd.docker.distribution.manifest.v2+json")
            .PUT(HttpRequest.BodyPublishers.ofByteArray(sourceManifestResponse.body()))
            .build();
        
        HttpResponse<Void> destManifestResponse = destClient.send(destManifestRequest, HttpResponse.BodyHandlers.discarding());
        
        if (destManifestResponse.statusCode() != 201 && destManifestResponse.statusCode() != 200) {
            logger.error("Error subiendo manifest al destination. Status: {}", destManifestResponse.statusCode());
            return false;
        }
        
        logger.info("Manifest subido al destination exitosamente");
        
        // 5. Extraer y migrar los layers (blobs)
        List<String> layerDigests = extractLayerDigests(manifestContent);
        logger.info("Total de layers a migrar: {}", layerDigests.size());
        
        for (String layerDigest : layerDigests) {
            String blobUrl = String.format("%s/artifactory/docker/%s/v2/%s/blobs/%s", 
                sourceUrl, sourceRepo, imageName, layerDigest);
            
            HttpRequest blobRequest = HttpRequest.newBuilder()
                .GET()
                .uri(URI.create(blobUrl))
                .header("Authorization", "Basic " + base64Encode(sourceUser + ":" + sourceKey))
                .build();
            
            HttpResponse<byte[]> blobResponse = sourceClient.send(blobRequest, HttpResponse.BodyHandlers.ofByteArray());
            
            if (blobResponse.statusCode() != 200) {
                logger.warn("Error descargando layer: {}. Status: {}", layerDigest, blobResponse.statusCode());
                continue;
            }
            
            // Subir el blob al destination
            String destBlobUrl = String.format("%s/artifactory/docker/%s/v2/%s/blobs/%s", 
                destUrl, destRepo, imageName, layerDigest);
            HttpRequest destBlobRequest = HttpRequest.newBuilder()
                .uri(URI.create(destBlobUrl))
                .header("Authorization", "Basic " + base64Encode(destUser + ":" + destKey))
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(blobResponse.body()))
                .build();
            
            HttpResponse<Void> destBlobResponse = destClient.send(destBlobRequest, HttpResponse.BodyHandlers.discarding());
            
            if (destBlobResponse.statusCode() != 201 && destBlobResponse.statusCode() != 200) {
                logger.warn("Error subiendo layer: {}. Status: {}", layerDigest, destBlobResponse.statusCode());
                continue;
            }
            
            logger.debug("Layer {} migrado exitosamente", layerDigest);
        }
        
        return true;
    }
    
    /**
     * Extrae el digest del manifest de los headers
     */
    private String extractDigestFromManifest(HttpResponse<byte[]> response) {
        List<String> headers = response.headers().map().get("Docker-Content-Digest");
        if (headers != null && !headers.isEmpty()) {
            return headers.get(0);
        }
        
        // Si no está en los headers, intentar parsear del content
        String content = new String(response.body());
        try {
            // Buscar el digest en el JSON
            String[] parts = content.split("\"digest\":\"");
            if (parts.length > 1) {
                String digest = parts[1].split("\"")[0];
                return digest;
            }
        } catch (Exception e) {
            logger.warn("No se pudo extraer digest del content");
        }
        
        return null;
    }
    
    /**
     * Extrae los digest de las capas del manifest
     */
    private List<String> extractLayerDigests(String manifestContent) {
        List<String> digests = new ArrayList<>();
        
        try {
            // Parseo simple de JSON para extraer layers
            String clean = manifestContent.replace("\n", "").replace("\r", "");
            
            // Buscar el array de layers
            int layersStart = clean.indexOf("\"layers\":[");
            if (layersStart > 0) {
                String layersContent = clean.substring(layersStart + 10);
                int layersEnd = layersContent.indexOf("]");
                if (layersEnd > 0) {
                    layersContent = layersContent.substring(0, layersEnd);
                    
                    // Extraer todos los digest
                    String[] parts = layersContent.split("\"digest\":\"");
                    for (int i = 1; i < parts.length; i++) {
                        String digest = parts[i].split("\"")[0];
                        digests.add(digest);
                    }
                }
            }
        } catch (Exception e) {
            logger.warn("Error extrayendo layers: {}", e.getMessage());
        }
        
        return digests;
    }
    
    /**
     * Crea un HttpClient con configuración de proxy si es necesario
     */
    private HttpClient createHttpClient(String baseUrl) {
        HttpClient.Builder builder = HttpClient.newBuilder();
        
        if (config.getProxyHost() != null && !config.getProxyHost().isEmpty()) {
            ProxySelector proxySelector = new ProxySelector() {
                @Override
                public java.util.List<Proxy> select(URI uri) {
                    return java.util.List.of(new Proxy(Proxy.Type.HTTP, 
                        new InetSocketAddress(config.getProxyHost(), config.getProxyPort())));
                }
                
                @Override
                public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                    logger.warn("Conexión proxy fallida: {}", ioe.getMessage());
                }
            };
            builder.proxy(proxySelector);
            
            if (config.getProxyUsername() != null && !config.getProxyUsername().isEmpty()) {
                builder.authenticator(new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        return new PasswordAuthentication(
                            config.getProxyUsername(), 
                            config.getProxyPassword().toCharArray()
                        );
                    }
                });
            }
        }
        
        return builder.build();
    }
    
    /**
     * Codifica en Base64
     */
    private String base64Encode(String input) {
        return java.util.Base64.getEncoder().encodeToString(input.getBytes());
    }
    
    /**
     * Serializador simple de JSON sin dependencias externas
     */
    static class SimpleJsonSerializer {
        public String serialize(Map<String, Integer> map) {
            StringBuilder sb = new StringBuilder();
            sb.append("{");
            boolean first = true;
            for (Map.Entry<String, Integer> entry : map.entrySet()) {
                if (!first) sb.append(",");
                sb.append("\"").append(escapeJson(entry.getKey())).append("\":").append(entry.getValue());
                first = false;
            }
            sb.append("}");
            return sb.toString();
        }
        
        private String escapeJson(String value) {
            return value.replace("\\", "\\\\")
                       .replace("\"", "\\\"")
                       .replace("\n", "\\n")
                       .replace("\r", "\\r")
                       .replace("\t", "\\t");
        }
    }
    
    /**
     * Parser simple de JSON sin dependencias externas
     */
    static class SimpleJsonParser {
        public Map<String, Integer> parse(String content) {
            Map<String, Integer> map = new ConcurrentHashMap<>();
            if (content == null || content.isEmpty()) {
                return map;
            }
            
            String clean = content.trim();
            if (clean.startsWith("{") && clean.endsWith("}")) {
                clean = clean.substring(1, clean.length() - 1);
                String[] pairs = splitJsonPairs(clean);
                for (String pair : pairs) {
                    String[] keyValue = pair.split(":", 2);
                    if (keyValue.length == 2) {
                        String key = unescapeJson(keyValue[0].trim()).replace("\"", "");
                        try {
                            int value = Integer.parseInt(keyValue[1].trim());
                            map.put(key, value);
                        } catch (NumberFormatException e) {
                            logger.warn("Valor no numérico en progreso: {}", keyValue[1].trim());
                        }
                    }
                }
            }
            return map;
        }
        
        private String[] splitJsonPairs(String content) {
            List<String> pairs = new ArrayList<>();
            int depth = 0;
            int start = 0;
            
            for (int i = 0; i < content.length(); i++) {
                char c = content.charAt(i);
                if (c == '"' && (i == 0 || content.charAt(i-1) != '\\')) {
                    depth++;
                } else if (c == ',' && depth % 2 == 0) {
                    pairs.add(content.substring(start, i));
                    start = i + 1;
                }
            }
            if (start < content.length()) {
                pairs.add(content.substring(start));
            }
            
            return pairs.toArray(new String[0]);
        }
        
        private String unescapeJson(String value) {
            return value.replace("\\\"", "\"")
                       .replace("\\n", "\n")
                       .replace("\\r", "\r")
                       .replace("\\t", "\t")
                       .replace("\\\\", "\\");
        }
    }
}
