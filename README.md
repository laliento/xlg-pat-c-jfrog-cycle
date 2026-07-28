# JFrog Migration Tool

Herramienta para migrar artefactos y contenedores de JFrog on-premise a JFrog SaaS.

## Características

- Migración de artefactos Maven (.jar, .ear, etc.)
- Migración de imágenes Docker
- Paralelización configurable para agilizar la migración
- Persistencia de progreso para reanudar después de reinicios
- Manejo de proxy para acceso a JFrog SaaS

## Requisitos

- Java 21
- Maven 3.8+
- Podman instalado (para migración de imágenes Docker)

## Configuración

Configurar las variables de entorno:

```bash
# JFrog On-Premise
export ON_PREMISE_URL=https://artifactory.onpremise.local
export ON_PREMISE_USERNAME=tu-usuario
export ON_PREMISE_API_KEY=tu-api-key

# JFrog SaaS
export SAAS_URL=https://company.jfrog.io/artifactory
export SAAS_USERNAME=tu-usuario-saas
export SAAS_API_KEY=tu-api-key-saas

# Proxy (si es necesario para acceso a SaaS)
export PROXY_HOST=proxy.empresa.local
export PROXY_PORT=8080
export PROXY_USERNAME=usuario-proxy
export PROXY_PASSWORD=contraseña-proxy
```

## Estructura del Proyecto

```
src/
├── main/
│   ├── java/com/empresa/pat/c/jfrog/cycle/
│   │   ├── config/          # Configuración
│   │   │   └── MigrationConfig.java
│   │   ├── migration/       # Lógica de migración
│   │   │   ├── ArtifactMigrator.java
│   │   │   └── DockerImageMigrator.java
│   │   └── MigrationMain.java
│   └── resources/
│       ├── maven-artifacts.csv    # Artefactos Maven a migrar
│       └── docker-images.csv      # Imágenes Docker a migrar
```

## Archivos CSV

### maven-artifacts.csv
```
groupId,artifactId,version,repository,path,onPremiseUrl
com.company.enterprise,core-common,1.2.3,maven-gcg-enterprise-local,com/company/enterprise/core-common/1.2.3,https://artifactory.onpremise.local/artifactory
```

### docker-images.csv
```
repository,containerFolder,imageName,tag,onPremiseUrl,saasUrl
docker-gcg-init-local,mex-pat-xlg-d-170784,app-auth-service,1.0.0,https://artifactory.onpremise.local,https://company.jfrog.io/artifactory
```

## Compilación

```bash
mvn clean package
```

## Ejecución

```bash
mvn exec:java -Dexec.mainClass="com.empresa.pat.c.jfrog.cycle\MigrationMain"
```

O ejecutar el JAR generado:

```bash
java -jar target/jfrog-migration-tool-1.0.0-SNAPSHOT-jar-with-dependencies.jar
```

## Progreso

El progreso se guarda en el archivo `migration-progress.json` ubicado en `~/.jfrog-migration/`. Si la migración se interrumpe, al reiniciar continuará desde donde se quedó.

## Monitorización

El progreso se puede monitorear consultando el archivo de progreso o revisando los logs en tiempo real.

## Solución de Problemas

### Error: "podman: command not found"
Asegúrese de que Podman esté instalado y en el PATH del sistema.

### Error de conexión proxy
Verifique la configuración del proxy y las credenciales.

### Error en login a Artifactory
Verifique las credenciales y los tokens API configurados.

## Licencia

Propietario - Empresa