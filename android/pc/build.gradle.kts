plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main {
        kotlin.srcDir("../lib/src/main/java")
        kotlin.include("android/**", "**/PcEngine.kt", "**/PcStore.kt", "**/DictionaryStore.kt", "**/SettingsFile.kt", "**/SettingsNames.kt")
    }
}

dependencies {
    implementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Xss16m", "-Dsun.net.http.allowRestrictedHeaders=true")
    systemProperty("hachidori.dll", System.getenv("HACHIDORI_DLL") ?: "")
    systemProperty("hachidori.zip", System.getenv("HACHIDORI_ZIP") ?: "")
    systemProperty("hachidori.zipjp", System.getenv("HACHIDORI_ZIPJP") ?: "")
    systemProperty("hachidori.zipmedia", System.getenv("HACHIDORI_ZIPMEDIA") ?: "")
}
