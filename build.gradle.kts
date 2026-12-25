import org.gradle.api.file.RelativePath
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import java.io.File
import java.net.URI
import java.util.zip.ZipFile

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "1.9.24"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

/**
 * 在 Gradle 缓存里准备一份 Linux 版 IDEA 2022.3.3，只解压编译需要的 jar：
 * lib 目录下的全部 jar 与 Kotlin 标准库（CI 的 ubuntu runner 上没有本机安装的 IDEA，靠它来编译）。
 * 放在 ~/.gradle/caches 下，能被 GitHub Actions 的 actions/cache 缓存住。
 */
fun provisionIdeaDistribution(gradleUserHome: File): File {
    val version = "2022.3.3"
    val cacheRoot = File(gradleUserHome, "caches/stockview-idea-sdk")
    val sdkDir = File(cacheRoot, "ideaIC-$version")
    if (File(sdkDir, "lib").isDirectory) return sdkDir

    val url = "https://download.jetbrains.com/idea/ideaIC-$version.tar.gz"
    val archive = File(cacheRoot, "ideaIC-$version.tar.gz")
    cacheRoot.mkdirs()
    println("StockView: 未找到本机 IDEA 安装目录，下载编译用发行包 $url …")
    val conn = URI(url).toURL().openConnection()
    conn.connectTimeout = 30_000
    conn.readTimeout = 120_000
    conn.getInputStream().use { input -> archive.outputStream().use { out -> input.copyTo(out) } }
    println("StockView: 下载完成（${archive.length() / 1024 / 1024} MB），解压 lib/*.jar …")

    val tmp = File(cacheRoot, "extract-tmp")
    if (tmp.exists()) tmp.deleteRecursively()
    tmp.mkdirs()
    project.copy {
        from(project.tarTree(project.resources.gzip(archive)))
        include("*/lib/*.jar")
        include("*/plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar")
        includeEmptyDirs = false
        eachFile { relativePath = RelativePath(relativePath.isFile, *relativePath.segments.drop(1).toTypedArray()) }
        into(tmp)
    }
    if (sdkDir.exists()) sdkDir.deleteRecursively()
    tmp.renameTo(sdkDir)
    archive.delete()
    return sdkDir
}

/**
 * 编译目标优先指向本机安装的 IDEA（gradle.properties 的 ideaHome / 环境变量 IDEA_HOME），
 * 字节码与用户实际运行的 IDE 完全一致；本机没有时（如在 CI 上）自动下载 Linux 发行版到缓存。
 */
val ideaHomeProp: String? = providers.gradleProperty("ideaHome").orNull
val ideaHome: String? = listOfNotNull(
    ideaHomeProp,
    System.getenv("IDEA_HOME"),
    System.getProperty("idea.home.path"),
).firstOrNull { File(it, "lib").isDirectory }

val ideaDir: File = if (ideaHome != null) File(ideaHome) else provisionIdeaDistribution(gradle.gradleUserHomeDir)
val ideaLibDir: File = File(ideaDir, "lib")
val ideaKotlinStdlib: File = File(ideaDir, "plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar")

if (!ideaLibDir.isDirectory) {
    throw GradleException(
        "找不到 IDEA 编译依赖：${ideaLibDir.absolutePath}\n" +
            "请在 gradle.properties 里设置 ideaHome=你的 IntelliJ IDEA 安装路径"
    )
}

dependencies {
    compileOnly(fileTree(ideaLibDir) { include("*.jar") })
    compileOnly(files(ideaKotlinStdlib))
    testImplementation(files(ideaKotlinStdlib))
    // 测试要直接用 JBTable / QuoteCellRenderer，平台类必须进测试的编译与运行时 classpath
    testImplementation(files(fileTree(ideaLibDir) { include("*.jar") }))
}

val smokeTest = tasks.register<JavaExec>("smokeTest") {
    group = "verification"
    description = "用编译出来的类打真实行情接口，验证数据层"
    // 渲染器用到了 JBColor / UIUtil，测试运行时也要能加载平台类
    classpath = sourceSets.test.get().runtimeClasspath + files(fileTree(ideaLibDir) { include("*.jar") })
    mainClass.set("com.bigfish.stockview.smoke.SmokeTestKt")
    jvmArgs("-Dfile.encoding=UTF-8")
    // IDEA 运行时自带这些 opens，JBTable 的静态初始化需要
    jvmArgs(
        "--add-opens=java.desktop/javax.swing=ALL-UNNAMED",
        "--add-opens=java.desktop/java.awt=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
    )
    defaultCharacterEncoding = "UTF-8"
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // IDEA 2022.3 内置 kotlin-stdlib 1.7.x，禁止使用更新的 stdlib API
        apiVersion.set(KotlinVersion.KOTLIN_1_7)
        languageVersion.set(KotlinVersion.KOTLIN_1_7)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

val pluginJar = tasks.register<Jar>("pluginJar") {
    archiveBaseName.set("stockview")
    archiveVersion.set(version.toString())
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    from(sourceSets.main.get().output)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val buildPlugin = tasks.register<Zip>("buildPlugin") {
    group = "build"
    description = "打包成可以直接在 IDEA 里安装的插件 zip"
    archiveFileName.set("stockview-${version}.zip")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    into("stockview/lib") {
        from(pluginJar)
    }
}

tasks.named("build") { dependsOn(buildPlugin) }

/**
 * 离线结构自检：解析 plugin.xml，核对其中声明的每个类是否真的存在于产物里。
 * （本机无法下载官方 Plugin Verifier 的 IDE 包，故用这个做等效校验。）
 */
val verifyPluginStructure by tasks.registering {
    group = "verification"
    description = "校验插件包结构与 plugin.xml 声明的类"
    dependsOn(buildPlugin)
    val zipFile = buildPlugin.get().archiveFile
    val pluginXml = file("src/main/resources/META-INF/plugin.xml")
    inputs.file(zipFile)
    inputs.file(pluginXml)
    doLast {
        val problems = mutableListOf<String>()
        val zip = ZipFile(zipFile.get().asFile)
        try {
            val jarEntry = zip.entries().asSequence()
                .firstOrNull { it.name.endsWith(".jar") && it.name.startsWith("stockview/lib/") }
            if (jarEntry == null) {
                problems += "zip 内没有 stockview/lib/*.jar"
            } else {
                val tmp = File.createTempFile("stockview", ".jar")
                tmp.deleteOnExit()
                zip.getInputStream(jarEntry).use { input ->
                    tmp.outputStream().use { out -> input.copyTo(out) }
                }

                val jar = ZipFile(tmp)
                val classNames = try {
                    jar.entries().asSequence()
                        .filter { it.name.endsWith(".class") }
                        .map { it.name.removeSuffix(".class").replace('/', '.') }
                        .toSet()
                } finally {
                    jar.close()
                }

                val declared = Regex("""(?:implementation|serviceImplementation|factoryClass|instance|class)="([\w.$]+)"""")
                    .findAll(pluginXml.readText())
                    .map { it.groupValues[1] }
                    .filter { it.startsWith("com.bigfish") }
                    .toList()

                declared.forEach { cls ->
                    if (cls !in classNames) problems += "plugin.xml 声明的类不存在：$cls"
                }
                println("plugin.xml 声明了 ${declared.size} 个自有类，产物中 ${classNames.size} 个 class")
            }
        } finally {
            zip.close()
        }

        if (problems.isNotEmpty()) {
            throw GradleException("插件结构校验失败：\n" + problems.joinToString("\n"))
        }
        println("插件结构校验通过：${zipFile.get().asFile.absolutePath}")
    }
}

tasks.named("check") { dependsOn(verifyPluginStructure) }
