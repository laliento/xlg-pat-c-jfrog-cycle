package com.empresa.pat.c.jfrog.cycle.config;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Clase para cargar y mantener la configuración de la migración.
 */
public class MigrationConfig {
    
    private static final String CONFIG_FILE = "migration.properties";
    private static final String PROGRESS_FILE = "migration-progress.json";
    
    // Configuración del JFrog On-Premise
    private String onPremiseUrl;
    private String onPremiseUsername;
    private String onPremiseApiKey;
    
    // Configuración del JFrog SaaS
    private String saasUrl;
    private String saasUsername;
    private String saasApiKey;
    
    // Proxy configuration
    private String proxyHost;
    private int proxyPort;
    private String proxyUsername;
    private String proxyPassword;
    
    // Rutas
    private Path tempDirectory;
    private Path progressFile;
    
    // Parámetros de migración
    private boolean parallelExecution;
    private int parallelThreads;
    
    public MigrationConfig() {
        // Valores por defecto
        this.onPremiseUrl = System.getenv("ON_PREMISE_URL");
        this.onPremiseUsername = System.getenv("ON_PREMISE_USERNAME");
        this.onPremiseApiKey = System.getenv("ON_PREMISE_API_KEY");
        this.saasUrl = System.getenv("SAAS_URL");
        this.saasUsername = System.getenv("SAAS_USERNAME");
        this.saasApiKey = System.getenv("SAAS_API_KEY");
        this.proxyHost = System.getenv("PROXY_HOST");
        this.proxyPort = getEnvInt("PROXY_PORT", 8080);
        this.proxyUsername = System.getenv("PROXY_USERNAME");
        this.proxyPassword = System.getenv("PROXY_PASSWORD");
        
        this.tempDirectory = Paths.get(System.getProperty("java.io.tmpdir"), "jfrog-migration");
        this.progressFile = Paths.get(System.getProperty("user.home"), ".jfrog-migration", PROGRESS_FILE);
        
        this.parallelExecution = true;
        this.parallelThreads = Runtime.getRuntime().availableProcessors();
    }
    
    // Getters y Setters
    public String getOnPremiseUrl() { return onPremiseUrl; }
    public void setOnPremiseUrl(String onPremiseUrl) { this.onPremiseUrl = onPremiseUrl; }
    
    public String getOnPremiseUsername() { return onPremiseUsername; }
    public void setOnPremiseUsername(String onPremiseUsername) { this.onPremiseUsername = onPremiseUsername; }
    
    public String getOnPremiseApiKey() { return onPremiseApiKey; }
    public void setOnPremiseApiKey(String onPremiseApiKey) { this.onPremiseApiKey = onPremiseApiKey; }
    
    public String getSaasUrl() { return saasUrl; }
    public void setSaasUrl(String saasUrl) { this.saasUrl = saasUrl; }
    
    public String getSaasUsername() { return saasUsername; }
    public void setSaasUsername(String saasUsername) { this.saasUsername = saasUsername; }
    
    public String getSaasApiKey() { return saasApiKey; }
    public void setSaasApiKey(String saasApiKey) { this.saasApiKey = saasApiKey; }
    
    public String getProxyHost() { return proxyHost; }
    public void setProxyHost(String proxyHost) { this.proxyHost = proxyHost; }
    
    public int getProxyPort() { return proxyPort; }
    public void setProxyPort(int proxyPort) { this.proxyPort = proxyPort; }
    
    public String getProxyUsername() { return proxyUsername; }
    public void setProxyUsername(String proxyUsername) { this.proxyUsername = proxyUsername; }
    
    public String getProxyPassword() { return proxyPassword; }
    public void setProxyPassword(String proxyPassword) { this.proxyPassword = proxyPassword; }
    
    public Path getTempDirectory() { return tempDirectory; }
    public void setTempDirectory(Path tempDirectory) { this.tempDirectory = tempDirectory; }
    
    public Path getProgressFile() { return progressFile; }
    public void setProgressFile(Path progressFile) { this.progressFile = progressFile; }
    
    public boolean isParallelExecution() { return parallelExecution; }
    public void setParallelExecution(boolean parallelExecution) { this.parallelExecution = parallelExecution; }
    
    public int getParallelThreads() { return parallelThreads; }
    public void setParallelThreads(int parallelThreads) { this.parallelThreads = parallelThreads; }
    
    /**
     * Obtiene un valor entero de variables de entorno con valor por defecto
     */
    private int getEnvInt(String key, int defaultValue) {
        String value = System.getenv(key);
        if (value != null) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                return defaultValue;
            }
        }
        return defaultValue;
    }
}
