plugins {
    java
    id("com.gradleup.shadow") version "9.3.1"
}

group = "vn.myplugin"
version = "2.0.0-dev"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.codemc.io/repository/maven-releases/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.4.build.+")
    // PacketEvents is embedded and relocated into MyPlugin.jar; the server does not need it separately.
    implementation("com.github.retrooper:packetevents-spigot:2.15.0")
    // PacketEvents references Gson at runtime; include it explicitly before Shadow relocation.
    implementation("com.google.code.gson:gson:2.13.1")
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.encoding = "UTF-8"
}

tasks.jar {
    archiveClassifier.set("unshaded")
}

tasks.shadowJar {
    archiveClassifier.set("")
    // Keep sqlite's native resource lookup paths intact; it is private to this plugin jar.
    relocate("com.github.retrooper.packetevents", "vn.myplugin.internal.libs.packetevents.api")
    relocate("io.github.retrooper.packetevents", "vn.myplugin.internal.libs.packetevents.impl")
    relocate("net.kyori", "vn.myplugin.internal.libs.kyori")
    relocate("com.google.gson", "vn.myplugin.internal.libs.gson")
    mergeServiceFiles()
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
