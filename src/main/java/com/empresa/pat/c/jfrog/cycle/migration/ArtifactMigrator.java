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
 * Clase para migrar artefactos Maven desde JFrog on-premise a JFrog SaaS.
 */
public class ArtifactMigrator {
    
    private static final Logger logger = LoggerFactory.getLogger(ArtifactMigrator.class);
    
    private final MigrationConfig config;
    private final Path progressFile;
    private final Map<String, Integer> progressMap;
    
    public ArtifactMigrator(MigrationConfig config) {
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
     * Lee el CSV y procesa los artefactos
     */
    public void migrateArtifacts(String csvFilePath) throws IOException {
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
            logger.info("Total de artefactos en CSV: {}", records.size());
            
            // Filtrar los que ya han sido procesados
            List<CSVRecord> toProcess = records.stream()
                .filter(record -> {
                    String artifactKey = record.get("groupId") + ":" + 
                                        record.get("artifactId") + ":" + 
                                        record.get("version");
                    return !progressMap.containsKey(artifactKey) || 
                           progressMap.get(artifactKey) < 100;
                })
                .collect(Collectors.toList());
                
            logger.info("Artefactos pendientes de procesar: {}", toProcess.size());
            
            if (config.isParallelExecution()) {
                migrateArtifactsParallel(toProcess);
            } else {
                migrateArtifactsSequential(toProcess);
            }
            
            logger.info("Migración de artefactos completada");
        }
    }
    
    /**
     * Migración secuencial (para depuración)
     */
    private void migrateArtifactsSequential(List<CSVRecord> records) {
        for (CSVRecord record : records) {
            processArtifact(record);
            saveProgress();
        }
    }
    
    /**
     * Migración en paralelo usando ExecutorService
     */
    private void migrateArtifactsParallel(List<CSVRecord> records) {
        ExecutorService executor = Executors.newFixedThreadPool(config.getParallelThreads());
        CountDownLatch latch = new CountDownLatch(records.size());
        
        for (CSVRecord record : records) {
            executor.submit(() -> {
                try {
                    processArtifact(record);
                } finally {
                    latch.countDown();
                }
            });
        }
        
        try {
            latch.await();
            executor.shutdown();
            if (!executor.awaitTermination(60, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            logger.error("Migración interrumpida", e);
            executor.shutdownNow();
        }
    }
    
    /**
     * Procesa un único artefacto: descarga del on-premise y sube al SaaS
     */
    private void processArtifact(CSVRecord record) {
        String groupId = record.get("groupId");
        String artifactId = record.get("artifactId");
        String version = record.get("version");
        String repository = record.get("repository");
        String path = record.get("path");
        String onPremiseUrl = record.get("onPremiseUrl");
        String extension = record.get("extension");
        
        String artifactKey = groupId + ":" + artifactId + ":" + version;
        
        try {
            logger.info("Procesando artefacto: {} (extension: {})", artifactKey, extension);
            
            // Construir rutas usando la extensión del CSV
            String artifactPath = path + "." + extension;
            String artifactUrl = onPremiseUrl + "/artifactory/" + repository + "/" + artifactPath;
            
            // Descargar artefacto desde on-premise (SIN proxy)
            Path downloadPath = downloadArtifact(artifactUrl, config.getOnPremiseUsername(), config.getOnPremiseApiKey(), extension, false);
            
            if (downloadPath == null) {
                logger.error("No se pudo descargar el artefacto: {}", artifactKey);
                progressMap.put(artifactKey, -1);
                return;
            }
            
            logger.info("Artefacto descargado localmente: {}", downloadPath);
            
            // Subir al SaaS (CON proxy)
            String saasArtifactUrl = config.getSaasUrl() + "/artifactory/" + repository + "/" + artifactPath;
            boolean uploaded = uploadArtifact(saasArtifactUrl, downloadPath, config.getSaasUsername(), config.getSaasApiKey(), extension, true);
            
            if (!uploaded) {
                logger.error("No se pudo subir el artefacto: {}", artifactKey);
                progressMap.put(artifactKey, -1);
                return;
            }
            
            logger.info("Artefacto subido exitosamente: {}", artifactKey);
            
            // Marcar como completado
            progressMap.put(artifactKey, 100);
            
            // Limpiar archivo temporal
            Files.deleteIfExists(downloadPath);
            
        } catch (Exception e) {
            logger.error("Error al procesar artefacto {}: {}", artifactKey, e.getMessage(), e);
            // Guardar el estado de error
            progressMap.put(artifactKey, -1);
        }
    }
    
    /**
     * Descarga un artefacto usando HTTP con autenticación
     */
    private Path downloadArtifact(String url, String username, String apiKey, String extension, boolean useProxy) throws IOException, InterruptedException {
        Path tempFile = Files.createTempFile("artifact-", "." + extension);
        
        HttpClient client = createHttpClient(useProxy);
        HttpRequest request = HttpRequest.newBuilder()
            .GET()
            .uri(URI.create(url))
            .header("Authorization", "Basic " + base64Encode(username + ":" + apiKey))
            .build();
        
        HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        
        if (response.statusCode() == 200) {
            Files.write(tempFile, response.body());
            return tempFile;
        } else {
            logger.error("Error descargando artifacto. Status: {}", response.statusCode());
            Files.deleteIfExists(tempFile);
            return null;
        }
    }
    
    /**
     * Sube un artefacto usando HTTP con autenticación
     */
    private boolean uploadArtifact(String url, Path filePath, String username, String apiKey, String extension, boolean useProxy) throws IOException, InterruptedException {
        HttpClient client = createHttpClient(useProxy);
        
        byte[] content = Files.readAllBytes(filePath);
        
        String contentType = getContentTypeForExtension(extension);
        
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Basic " + base64Encode(username + ":" + apiKey))
            .header("Content-Type", contentType)
            .PUT(HttpRequest.BodyPublishers.ofByteArray(content))
            .build();
        
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        
        if (response.statusCode() == 201 || response.statusCode() == 200) {
            return true;
        } else {
            logger.error("Error subiendo artifacto. Status: {}", response.statusCode());
            return false;
        }
    }
    
    /**
     * Obtiene el Content-Type apropiado según la extensión del archivo
     */
    private String getContentTypeForExtension(String extension) {
        switch (extension.toLowerCase()) {
            case "jar":
                return "application/java-archive";
            case "war":
                return "application/java-archive";
            case "ear":
                return "application/ear";
            case "zip":
                return "application/zip";
            case "tar":
                return "application/x-tar";
            case "gz":
                return "application/gzip";
            case "tar.gz":
                return "application/x-gzip";
            case "pom":
                return "text/xml";
            case "xml":
                return "text/xml";
            default:
                return "application/octet-stream";
        }
    }
    
    /**
     * Crea un HttpClient con configuración de proxy según el parámetro useProxy
     * useProxy = true  → usa proxy (para JFrog SaaS)
     * useProxy = false → sin proxy (para JFrog On-Premise)
     */
    private HttpClient createHttpClient(boolean useProxy) {
        HttpClient.Builder builder = HttpClient.newBuilder();
        
        // Solo usar proxy si useProxy es true Y hay configuración de proxy
        if (useProxy && config.getProxyHost() != null && !config.getProxyHost().isEmpty()) {
            logger.info("Usando proxy para conexión: {}://{}:{}", 
                config.getProxyHost(), config.getProxyPort());
            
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
        } else {
            logger.debug("Conexión directa (sin proxy)");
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
