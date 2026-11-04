import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.2.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "com.pedrohenriquea"
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Sem pontes de compatibilidade: não sobrescreve métodos padrão (depreciados ou internos) das interfaces da IDE.
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity(providers.gradleProperty("platformVersion"))
        bundledPlugin("Git4Idea")
        testFramework(TestFrameworkType.Platform)
    }
    // Leitura das conversas do Copilot para JetBrains (banco Xodus). O Kotlin vem da IDE.
    implementation("org.jetbrains.xodus:xodus-entity-store:2.0.1") {
        exclude(group = "org.jetbrains.kotlin")
        exclude(group = "org.slf4j")
    }
    // Banco novo do Copilot 1.20+ (Nitrite sobre H2 MVStore). Em execução, as classes vêm do próprio plugin
    // Copilot (dependência opcional no plugin.xml), na mesma versão que ele usa para gravar.
    compileOnly("com.h2database:h2-mvstore:2.2.224")
    testImplementation("com.h2database:h2-mvstore:2.2.224")
    testImplementation("org.dizitart:nitrite:4.3.0")
    testImplementation("org.dizitart:nitrite-mvstore-adapter:4.3.0")
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = "243"
            untilBuild = provider { null }
        }
        // "What's New" da página no Marketplace: a seção da versão atual no CHANGELOG.md.
        changeNotes = providers.gradleProperty("pluginVersion").map { changeNotesHtml(file("CHANGELOG.md").readText(), it) }
    }
    publishing {
        token = providers.environmentVariable("JETBRAINS_MARKETPLACE_TOKEN")
        // Canal padrão (Stable), o mesmo da primeira versão enviada pelo site.
    }
    pluginVerification {
        ides {
            create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.IntellijIdeaCommunity, providers.gradleProperty("platformVersion"))
        }
    }
}

/** Seção "## <versão>" do CHANGELOG.md em HTML simples: itens com "- ", **negrito** e `código`. */
fun changeNotesHtml(changelog: String, version: String): String {
    val section = changelog.substringAfter("## $version\n", "").substringBefore("\n## ").trim()
    require(section.isNotEmpty()) { "CHANGELOG.md não tem a seção \"## $version\"." }
    fun inline(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>")
        .replace(Regex("`(.+?)`"), "<code>$1</code>")
    val items = section.lines().fold(mutableListOf<String>()) { acc, line ->
        when {
            line.startsWith("- ") -> acc.add(line.removePrefix("- "))
            line.isNotBlank() && acc.isNotEmpty() -> acc[acc.lastIndex] = acc.last() + " " + line.trim()
            line.isNotBlank() -> acc.add(line.trim())
        }
        acc
    }
    return "<ul>" + items.joinToString("") { "<li>${inline(it)}</li>" } + "</ul>"
}

tasks {
    wrapper {
        gradleVersion = "9.4.1"
    }
}
