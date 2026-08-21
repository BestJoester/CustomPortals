plugins {
    java
}

group = "com.joey"
version = "1.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.william278.net/releases/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.2.build.112-stable")
    compileOnly("net.william278.husksync:husksync-bukkit:3.8.7+1.21.8")
}

tasks.jar {
    archiveBaseName.set("CustomPortals")
}
