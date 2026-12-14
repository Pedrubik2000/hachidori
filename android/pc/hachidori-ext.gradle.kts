val hd = rootProject.file("hachidori")
val hdBuild = layout.buildDirectory.dir("hachidori-android")
val hdOverride = (findProperty("hdExtOverride") as String?)?.takeIf { it.isNotBlank() }

val hdAndroid = tasks.register<Exec>("hdAndroid") {
    inputs.dir(File(hd, "extension"))
    inputs.files(File(hd, "android/popup.html"), File(hd, "android/popup.js"))
    outputs.dir(hdBuild)
    commandLine((findProperty("hdPython") as String?) ?: "python", File(hd, "scripts/build-android.py").path, "--output-dir", hdBuild.get().asFile.path)
}

tasks.register<Sync>("hdExt") {
    if (hdOverride == null) dependsOn(hdAndroid)
    from(hdOverride ?: hdBuild) { exclude("android/lib/**", "android/pc/**") }
    into(file(findProperty("hdExtInto") as String))
}
