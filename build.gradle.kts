import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.3.20"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.review"
version = "0.7.0"

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        val localIde = providers.gradleProperty("localIdePath").orNull
        if (localIde != null && file(localIde).exists()) local(localIde) else intellijIdea("2026.3")
        bundledPlugin("com.intellij.mcpServer")
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

kotlin {
    jvmToolchain(25)
    // No bridge methods for platform interface defaults (they show up as deprecated-API use in Plugin Verifier).
    compilerOptions { jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY) }
}

/** The newest CHANGELOG.md section as HTML, shown as the plugin's change notes. */
fun latestChangeNotes(): String {
    val section = file("CHANGELOG.md").readLines()
        .dropWhile { !it.startsWith("## ") }.drop(1)
        .takeWhile { !it.startsWith("## ") }
    val html = StringBuilder()
    var inList = false
    fun inline(s: String) = s.replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>").replace(Regex("\\*(.+?)\\*"), "<i>$1</i>")
        .replace(Regex("`(.+?)`"), "<code>$1</code>")
    for (line in section) {
        val item = line.startsWith("- ")
        if (inList && !item) { html.append("</ul>"); inList = false }
        when {
            line.startsWith("### ") -> html.append("<h3>${line.removePrefix("### ")}</h3>")
            item -> { if (!inList) { html.append("<ul>"); inList = true }; html.append("<li>${inline(line.drop(2))}</li>") }
        }
    }
    if (inList) html.append("</ul>")
    return html.toString()
}

intellijPlatform {
    buildSearchableOptions = false
    pluginConfiguration {
        version = project.version.toString()
        changeNotes = latestChangeNotes()
        ideaVersion {
            sinceBuild = "263"
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        ides { recommended() }
    }
    // Signing and publishing read secrets from the environment; nothing secret lives in the repo.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // Versions like 1.0.0-beta go to the "beta" channel; plain versions go to the default channel.
        channels = providers.provider { listOf(project.version.toString().substringAfter('-', "").substringBefore('.').ifEmpty { "default" }) }
    }
}
