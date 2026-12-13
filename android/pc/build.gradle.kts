plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main {
        kotlin.srcDir("../lib/src/main/java")
        kotlin.include("android/**", "**/Pc*.kt", "**/HachidoriPc.kt", "**/DictionaryStore.kt", "**/SettingsFile.kt", "**/SettingsNames.kt", "**/AnkiPreset.kt")
    }
}

dependencies {
    implementation("org.json:json:20240303")
    implementation("me.friwi:jcefmaven:135.0.20")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly("net.java.dev.jna:jna:5.16.0")
    testImplementation("net.java.dev.jna:jna:5.16.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    forkEvery = 1
    jvmArgs("-Xss16m", "-Dsun.net.http.allowRestrictedHeaders=true", "-Djava.awt.headless=false")
    systemProperty("hachidori.ext", System.getenv("HACHIDORI_EXT") ?: "")
    systemProperty("hachidori.jcef", System.getenv("HACHIDORI_JCEF") ?: "")
    testLogging { showStandardStreams = true }
    systemProperty("hachidori.dll", System.getenv("HACHIDORI_DLL") ?: "")
    systemProperty("hachidori.zip", System.getenv("HACHIDORI_ZIP") ?: "")
    systemProperty("hachidori.zipjp", System.getenv("HACHIDORI_ZIPJP") ?: "")
    systemProperty("hachidori.zipmedia", System.getenv("HACHIDORI_ZIPMEDIA") ?: "")
}
