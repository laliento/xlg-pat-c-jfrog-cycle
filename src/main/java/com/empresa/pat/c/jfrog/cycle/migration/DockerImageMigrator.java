package com.empresa.pat.c.jfrog.cycle.migration;

import com.empresa.pat.c.jfrog.cycle.config.MigrationConfig;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

/**
 * Clase para migrar imágenes Docker desde JFrog on-premise a JFrog SaaS usando Podman.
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
            
            // Construir nombre completo de la imagen
            String sourceImage = String.format("%s/%s/%s/%s:%s", 
                onPremiseUrl.replace("https://", "").replace("http://", ""),
                repository,
                containerFolder,
                imageName,
                tag);
            
            String destImage = String.format("%s/%s/%s/%s:%s",
                config.getSaasUrl().replace("https://", "").replace("http://", ""),
                repository,
                containerFolder,
                imageName,
                tag);
            
            logger.info("Imagen origen: {}", sourceImage);
            logger.info("Imagen destino: {}", destImage);
            
            // Configurar variables de entorno para el proxy (SOLO para SaaS)
            Map<String, String> envOnPremise = System.getenv();
            Map<String, String> envSaaS = new HashMap<>(System.getenv());
            if (config.getProxyHost() != null && !config.getProxyHost().isEmpty()) {
                envSaaS.put("HTTP_PROXY", String.format("http://%s:%d", config.getProxyHost(), config.getProxyPort()));
                envSaaS.put("HTTPS_PROXY", String.format("http://%s:%d", config.getProxyHost(), config.getProxyPort()));
                logger.info("Proxy configurado para conexiones a JFrog SaaS");
            }
            
            // Login en JFrog on-premise (SIN proxy)
            logger.info("Haciendo login en JFrog on-premise (sin proxy)...");
            String loginCmd = String.format("podman login -u %s -p %s %s",
                config.getOnPremiseUsername(),
                config.getOnPremiseApiKey(),
                onPremiseUrl.replace("https://", "").replace("http://", ""));
            
            ProcessBuilder loginBuilder = new ProcessBuilder("sh", "-c", loginCmd);
            for (Map.Entry<String, String> entry : envOnPremise.entrySet()) {
                loginBuilder.environment().put(entry.getKey(), entry.getValue());
            }
            Process loginProcess = loginBuilder.start();
            
            int loginExit = loginProcess.waitFor();
            if (loginExit != 0) {
                logger.error("Error en login a on-premise. Código de salida: {}", loginExit);
                BufferedReader reader = new BufferedReader(new InputStreamReader(loginProcess.getErrorStream()));
                String line;
                while ((line = reader.readLine()) != null) {
                    logger.error("Login error: {}", line);
                }
                progressMap.put(imageKey, -1);
                return;
            }
            logger.info("Login exitoso en JFrog on-premise (sin proxy)");
            
            // Login en JFrog SaaS (CON proxy)
            logger.info("Haciendo login en JFrog SaaS (con proxy)...");
            String saasUrlClean = config.getSaasUrl().replace("https://", "").replace("http://", "");
            String saasLoginCmd = String.format("podman login -u %s -p %s %s",
                config.getSaasUsername(),
                config.getSaasApiKey(),
                saasUrlClean);
            
            ProcessBuilder saasLoginBuilder = new ProcessBuilder("sh", "-c", saasLoginCmd);
            for (Map.Entry<String, String> entry : envSaaS.entrySet()) {
                saasLoginBuilder.environment().put(entry.getKey(), entry.getValue());
            }
            Process saasLoginProcess = saasLoginBuilder.start();
            
            int saasLoginExit = saasLoginProcess.waitFor();
            if (saasLoginExit != 0) {
                logger.error("Error en login a SaaS. Código de salida: {}", saasLoginExit);
                progressMap.put(imageKey, -1);
                return;
            }
            logger.info("Login exitoso en JFrog SaaS (con proxy)");
            
            // Pull de la imagen desde on-premise (SIN proxy)
            logger.info("Pull de la imagen desde on-premise (sin proxy): {}", sourceImage);
            ProcessBuilder pullBuilder = new ProcessBuilder("sh", "-c", "podman pull " + sourceImage);
            for (Map.Entry<String, String> entry : envOnPremise.entrySet()) {
                pullBuilder.environment().put(entry.getKey(), entry.getValue());
            }
            Process pullProcess = pullBuilder.start();
            
            int pullExit = pullProcess.waitFor();
            if (pullExit != 0) {
                logger.error("Error en pull. Código de salida: {}", pullExit);
                progressMap.put(imageKey, -1);
                return;
            }
            logger.info("Imagen descargada localmente: {}", sourceImage);
            
            // Tag para el destino
            logger.info("Tagging para destino (sin proxy - operación local): {}", destImage);
            ProcessBuilder tagBuilder = new ProcessBuilder("sh", "-c", "podman tag " + sourceImage + " " + destImage);
            for (Map.Entry<String, String> entry : envOnPremise.entrySet()) {
                tagBuilder.environment().put(entry.getKey(), entry.getValue());
            }
            Process tagProcess = tagBuilder.start();
            
            int tagExit = tagProcess.waitFor();
            if (tagExit != 0) {
                logger.error("Error en tag. Código de salida: {}", tagExit);
                progressMap.put(imageKey, -1);
                return;
            }
            logger.info("Imagen tagged exitosamente");
            
            // Push al JFrog SaaS (CON proxy)
            logger.info("Push al JFrog SaaS (con proxy): {}", destImage);
            ProcessBuilder pushBuilder = new ProcessBuilder("sh", "-c", "podman push " + destImage);
            for (Map.Entry<String, String> entry : envSaaS.entrySet()) {
                pushBuilder.environment().put(entry.getKey(), entry.getValue());
            }
            Process pushProcess = pushBuilder.start();
            
            int pushExit = pushProcess.waitFor();
            if (pushExit != 0) {
                logger.error("Error en push. Código de salida: {}", pushExit);
                progressMap.put(imageKey, -1);
                return;
            }
            logger.info("Imagen subida exitosamente al JFrog SaaS");
            
            // Marcar como completado
            progressMap.put(imageKey, 100);
            
            logger.info("Eliminando imágenes locales (sin proxy)...");
            
            // Eliminar imagen fuente
            ProcessBuilder rmiSourceBuilder = new ProcessBuilder("sh", "-c", "podman rmi " + sourceImage);
            for (Map.Entry<String, String> entry : envOnPremise.entrySet()) {
                rmiSourceBuilder.environment().put(entry.getKey(), entry.getValue());
            }
            Process rmiSource = rmiSourceBuilder.start();
            rmiSource.waitFor();
            
            // Eliminar imagen destino (ya está subida)
            ProcessBuilder rmiDestBuilder = new ProcessBuilder("sh", "-c", "podman rmi " + destImage);
            for (Map.Entry<String, String> entry : envOnPremise.entrySet()) {
                rmiDestBuilder.environment().put(entry.getKey(), entry.getValue());
            }
            Process rmiDest = rmiDestBuilder.start();
            rmiDest.waitFor();
            
            logger.info("Imágenes locales eliminadas: {}", imageKey);
            
        } catch (Exception e) {
            logger.error("Error al procesar imagen {}: {}", imageKey, e.getMessage(), e);
            progressMap.put(imageKey, -1);
        }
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
