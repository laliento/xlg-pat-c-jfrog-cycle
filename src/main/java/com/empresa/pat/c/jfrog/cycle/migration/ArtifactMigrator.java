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
 * Usa REST API directa de JFrog (compatible con todas las versiones).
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
        
        String artifactKey = groupId + ":" + artifactId + ":" + version;
        
        try {
            logger.info("Procesando artefacto: {}", artifactKey);
            
            // Construir rutas
            String artifactPath = path + ".jar";
            
            // Descargar artefacto desde on-premise
            Path downloadPath = downloadArtifact(onPremiseUrl, repository, artifactPath, 
                config.getOnPremiseUsername(), config.getOnPremiseApiKey());
            
            if (downloadPath == null) {
                logger.error("No se pudo descargar el artefacto: {}", artifactKey);
                progressMap.put(artifactKey, -1);
                return;
            }
            
            logger.info("Artefacto descargado localmente: {}", downloadPath);
            
            // Subir al SaaS
            boolean uploaded = uploadArtifact(config.getSaasUrl(), repository, artifactPath, downloadPath,
                config.getSaasUsername(), config.getSaasApiKey());
            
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
     * Descarga un artefacto usando REST API
     */
    private Path downloadArtifact(String baseUrl, String repository, String artifactPath, 
                                  String username, String apiKey) throws IOException, InterruptedException {
        Path tempFile = Files.createTempFile("artifact-", ".jar");
        
        String url = String.format("%s/artifactory/%s/%s", baseUrl, repository, artifactPath);
        
        HttpClient client = createHttpClient();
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
     * Sube un artefacto usando REST API
     */
    private boolean uploadArtifact(String baseUrl, String repository, String artifactPath, Path filePath, 
                                   String username, String apiKey) throws IOException, InterruptedException {
        String url = String.format("%s/artifactory/%s/%s", baseUrl, repository, artifactPath);
        
        HttpClient client = createHttpClient();
        
        byte[] content = Files.readAllBytes(filePath);
        
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Basic " + base64Encode(username + ":" + apiKey))
            .header("Content-Type", "application/java-archive")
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
     * Crea un HttpClient con configuración de proxy si es necesario
     */
    private HttpClient createHttpClient() {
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
