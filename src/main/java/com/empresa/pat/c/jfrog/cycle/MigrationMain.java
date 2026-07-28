package com.empresa.pat.c.jfrog.cycle;

import com.empresa.pat.c.jfrog.cycle.config.MigrationConfig;
import com.empresa.pat.c.jfrog.cycle.migration.ArtifactMigrator;
import com.empresa.pat.c.jfrog.cycle.migration.DockerImageMigrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Clase principal para la migración de JFrog.
 */
public class MigrationMain {
    
    private static final Logger logger = LoggerFactory.getLogger(MigrationMain.class);
    
    public static void main(String[] args) {
        logger.info("=== Iniciando JFrog Migration Tool ===");
        
        // Crear configuración
        MigrationConfig config = new MigrationConfig();
        
        // Validar configuración básica
        validateConfig(config);
        
        // Crear directorio temporal si no existe
        try {
            Files.createDirectories(config.getTempDirectory());
            logger.info("Directorio temporal: {}", config.getTempDirectory());
        } catch (IOException e) {
            logger.error("Error al crear directorio temporal: {}", e.getMessage());
            System.exit(1);
        }
        
        // Rutas de los archivos CSV
        String mavenCsvPath = "src/main/resources/maven-artifacts.csv";
        String dockerCsvPath = "src/main/resources/docker-images.csv";
        
        logger.info("=== Migrando Artefactos Maven ===");
        try {
            ArtifactMigrator artifactMigrator = new ArtifactMigrator(config);
            artifactMigrator.migrateArtifacts(mavenCsvPath);
            logger.info("Migración de artefactos Maven completada");
        } catch (IOException e) {
            logger.error("Error en migración de artefactos: {}", e.getMessage(), e);
            System.exit(1);
        }
        
        logger.info("=== Migrando Imágenes Docker ===");
        try {
            DockerImageMigrator dockerMigrator = new DockerImageMigrator(config);
            dockerMigrator.migrateDockerImages(dockerCsvPath);
            logger.info("Migración de imágenes Docker completada");
        } catch (IOException | InterruptedException e) {
            logger.error("Error en migración de imágenes Docker: {}", e.getMessage(), e);
            System.exit(1);
        }
        
        logger.info("=== Migración Completada ===");
        
        // Limpiar directorio temporal
        try {
            Files.list(config.getTempDirectory()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    logger.warn("No se pudo borrar: {}", path, e);
                }
            });
            logger.info("Directorio temporal limpiado");
        } catch (IOException e) {
            logger.warn("No se pudo limpiar el directorio temporal: {}", e.getMessage());
        }
    }
    
    /**
     * Valida que la configuración mínima esté presente.
     */
    private static void validateConfig(MigrationConfig config) {
        boolean hasErrors = false;
        
        if (config.getOnPremiseUrl() == null || config.getOnPremiseUrl().isEmpty()) {
            logger.error("ON_PREMISE_URL no está configurada");
            hasErrors = true;
        }
        
        if (config.getOnPremiseUsername() == null || config.getOnPremiseUsername().isEmpty()) {
            logger.error("ON_PREMISE_USERNAME no está configurada");
            hasErrors = true;
        }
        
        if (config.getOnPremiseApiKey() == null || config.getOnPremiseApiKey().isEmpty()) {
            logger.error("ON_PREMISE_API_KEY no está configurada");
            hasErrors = true;
        }
        
        if (config.getSaasUrl() == null || config.getSaasUrl().isEmpty()) {
            logger.error("SAAS_URL no está configurada");
            hasErrors = true;
        }
        
        if (config.getSaasUsername() == null || config.getSaasUsername().isEmpty()) {
            logger.error("SAAS_USERNAME no está configurada");
            hasErrors = true;
        }
        
        if (config.getSaasApiKey() == null || config.getSaasApiKey().isEmpty()) {
            logger.error("SAAS_API_KEY no está configurada");
            hasErrors = true;
        }
        
        if (hasErrors) {
            logger.error("Configuración incompleta. Por favor configure las variables de entorno necesarias.");
            System.exit(1);
        }
    }
}
