import io.papermc.fill.model.BuildChannel
import io.papermc.paperweight.attribute.DevBundleOutput
import io.papermc.paperweight.util.*
import java.time.Instant
import kotlin.io.path.writeText

plugins {
    `java-library`
    `maven-publish`
    idea
    id("io.papermc.paperweight.core")
    id("io.papermc.fill.gradle") version "1.0.10"
}

val paperMavenPublicUrl = "https://repo.papermc.io/repository/maven-public/"

dependencies {
    mache("io.papermc:mache:1.21.11+build.1")
    paperclip("io.papermc:paperclip:3.0.3")
}

paperweight {
    minecraftVersion = providers.gradleProperty("mcVersion")
    gitFilePatches = false

    // Purpur start - Rebrand
    val purpur = forks.register("purpur") {
        upstream.patchDir("paperServer") {
            upstreamPath = "paper-server"
            excludes = setOf("src/minecraft", "patches", "build.gradle.kts")
            patchesDir = rootDirectory.dir("purpur-server/paper-patches")
            outputDir = rootDirectory.dir("paper-server")
        }
    }
    //activeFork = purpur // Lattice
    // Purpur end - Rebrand

    // Lattice start - Rebrand
    val lattice = forks.register("lattice") {
        forks = purpur
        upstream.patchRepo("paperServer") {
            upstreamRepo = purpur.patchedRepo("paperServer")
            patchesDir = rootDirectory.dir("lattice-server/paper-patches")
            outputDir = rootDirectory.dir("paper-server")
        }
        upstream.patchDir("purpurServer") {
            upstreamPath = "purpur-server"
            excludes = setOf(
                "src/minecraft",
                "paper-patches",
                "minecraft-patches",
                "build.gradle.kts",
                "build.gradle.kts.patch"
            )
            patchesDir = rootDirectory.dir("lattice-server/purpur-patches")
            outputDir = rootDirectory.dir("purpur-server")
        }
    }
    activeFork = lattice
    // Lattice end - Rebrand

    spigot {
        enabled = true
        buildDataRef = "17f77cee7117ab9d6175f088ae8962bfd04e61a9"
        packageVersion = "v1_21_R7" // also needs to be updated in MappingEnvironment
    }

    reobfPackagesToFix.addAll(
        "co.aikar.timings",
        "com.destroystokyo.paper",
        "com.mojang",
        "io.papermc.paper",
        "ca.spottedleaf",
        "net.kyori.adventure.bossbar",
        "net.minecraft",
        "org.bukkit.craftbukkit",
        "org.spigotmc",
    )

    updatingMinecraft {
        // oldPaperCommit = "c82b438b5b4ea0b230439b8e690e34708cd11ab3"
    }
}

tasks.generateDevelopmentBundle {
    libraryRepositories.addAll(
        "https://repo.maven.apache.org/maven2/",
        paperMavenPublicUrl,
    )
}

abstract class Services {
    @get:Inject
    abstract val archiveOperations: ArchiveOperations
}
val services = objects.newInstance<Services>()

if (project.providers.gradleProperty("publishDevBundle").isPresent) {
    val devBundleComponent = publishing.softwareComponentFactory.adhoc("devBundle")
    components.add(devBundleComponent)

    val devBundle = configurations.consumable("devBundle") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.ZIP))
        outgoing.artifact(tasks.generateDevelopmentBundle.flatMap { it.devBundleFile })
    }
    devBundleComponent.addVariantsFromConfiguration(devBundle) {}

    val runtime = configurations.consumable("serverRuntimeClasspath") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.SERVER_DEPENDENCIES))
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        extendsFrom(configurations.runtimeClasspath.get())
    }
    devBundleComponent.addVariantsFromConfiguration(runtime) {
        mapToMavenScope("runtime")
    }

    val compile = configurations.consumable("serverCompileClasspath") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.SERVER_DEPENDENCIES))
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        extendsFrom(configurations.compileClasspath.get())
    }
    devBundleComponent.addVariantsFromConfiguration(compile) {
        mapToMavenScope("compile")
    }

    tasks.withType(GenerateMavenPom::class).configureEach {
        doLast {
            val text = destination.readText()
            // Remove dependencies from pom, dev bundle is designed for gradle module metadata consumers
            destination.writeText(
                text.substringBefore("<dependencies>") + text.substringAfter("</dependencies>")
            )
        }
    }

    publishing {
        publications.create<MavenPublication>("devBundle") {
            artifactId = "dev-bundle"
            from(devBundleComponent)
        }
    }
}

// Purpur start - Rebrand
sourceSets {
    main {
        java { srcDir("../paper-server/src/main/java") }
        resources { srcDir("../paper-server/src/main/resources") }
        java { srcDir("../purpur-server/src/main/java") }
        resources { srcDir("../purpur-server/src/main/resources") }
    }
    test {
        java { srcDir("../paper-server/src/test/java") }
        resources { srcDir("../paper-server/src/test/resources") }
        java { srcDir("../purpur-server/src/test/java") }
        resources { srcDir("../purpur-server/src/test/resources") }
    }
}
val log4jPlugins = sourceSets.create("log4jPlugins") {
    java { srcDir("../paper-server/src/log4jPlugins/java") }
}
// Purpur end - Rebrand
configurations.named(log4jPlugins.compileClasspathConfigurationName) {
    extendsFrom(configurations.compileClasspath.get())
}
val alsoShade: Configuration by configurations.creating

val runtimeConfiguration by configurations.consumable("runtimeConfiguration") {
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    extendsFrom(configurations.getByName(sourceSets.main.get().runtimeElementsConfigurationName))
}

// Configure mockito agent that is needed in newer java versions
val mockitoAgent = configurations.register("mockitoAgent")
abstract class MockitoAgentProvider : CommandLineArgumentProvider {
    @get:CompileClasspath
    abstract val fileCollection: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> {
        return listOf("-javaagent:" + fileCollection.files.single().absolutePath)
    }
}

dependencies {
    implementation(project(":lattice-api")) // Purpur // Lattice
    implementation("ca.spottedleaf:concurrentutil:0.0.8")
    implementation("org.jline:jline-terminal-ffm:3.27.1") // use ffm on java 22+
    implementation("org.jline:jline-terminal-jni:3.27.1") // fall back to jni on java 21
    implementation("net.minecrell:terminalconsoleappender:1.3.0")
    implementation("net.kyori:adventure-text-serializer-ansi")

    /*
      Required to add the missing Log4j2Plugins.dat file from log4j-core
      which has been removed by Mojang. Without it, log4j has to classload
      all its classes to check if they are plugins.
      Scanning takes about 1-2 seconds so adding this speeds up the server start.
     */
    implementation("org.apache.logging.log4j:log4j-core:2.24.1")
    log4jPlugins.annotationProcessorConfigurationName("org.apache.logging.log4j:log4j-core:2.24.1") // Needed to generate meta for our Log4j plugins
    runtimeOnly(log4jPlugins.output)
    alsoShade(log4jPlugins.output)

    implementation("com.velocitypowered:velocity-native:3.4.0-SNAPSHOT") {
        isTransitive = false
    }
    implementation("io.netty:netty-codec-haproxy:4.2.7.Final") // Add support for proxy protocol
    implementation("org.apache.logging.log4j:log4j-iostreams:2.24.1")
    implementation("org.ow2.asm:asm-commons:9.8")
    implementation("org.spongepowered:configurate-yaml:4.2.0")

    implementation("org.mozilla:rhino-runtime:1.7.14") // Purpur
    implementation("org.mozilla:rhino-engine:1.7.14") // Purpur
    implementation("dev.omega24:upnp4j:1.0") // Purpur

    // Deps that were previously in the API but have now been moved here for backwards compat, eventually to be removed
    runtimeOnly("commons-lang:commons-lang:2.6")
    runtimeOnly("org.xerial:sqlite-jdbc:3.49.1.0")
    runtimeOnly("com.mysql:mysql-connector-j:9.2.0")
    runtimeOnly("com.lmax:disruptor:3.4.4")
    implementation("com.googlecode.json-simple:json-simple:1.1.1") { // change to runtimeOnly once Timings is removed
        isTransitive = false // includes junit
    }

    testImplementation("io.github.classgraph:classgraph:4.8.179") // For mob goal test
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testImplementation("org.junit.platform:junit-platform-suite-engine:1.12.2")
    testImplementation("org.hamcrest:hamcrest:2.2")
    testImplementation("org.mockito:mockito-core:5.14.1")
    mockitoAgent("org.mockito:mockito-core:5.14.1") { isTransitive = false } // Configure mockito agent that is needed in newer java versions
    testImplementation("org.ow2.asm:asm-tree:9.8")
    testImplementation("org.junit-pioneer:junit-pioneer:2.2.0") // CartesianTest

    implementation("net.neoforged:srgutils:1.0.9") // Mappings handling
    implementation("net.neoforged:AutoRenamingTool:2.0.3") // Remap plugins

    // Remap reflection
    val reflectionRewriterVersion = "0.0.3"
    implementation("io.papermc:reflection-rewriter:$reflectionRewriterVersion")
    implementation("io.papermc:reflection-rewriter-runtime:$reflectionRewriterVersion")
    implementation("io.papermc:reflection-rewriter-proxy-generator:$reflectionRewriterVersion")

    // Spark
    implementation("me.lucko:spark-api:0.1-20240720.200737-2")
    implementation("me.lucko:spark-paper:1.10.152")
}

tasks.jar {
    manifest {
        val git = Git(rootProject.layout.projectDirectory.path)
        val mcVersion = rootProject.providers.gradleProperty("mcVersion").get()
        val build = System.getenv("BUILD_NUMBER") ?: null
        val buildTime = if (build != null) Instant.now() else Instant.EPOCH // Purpur
        val gitHash = git.exec(providers, "rev-parse", "--short=7", "HEAD").get().trim()
        val implementationVersion = "$mcVersion-${build ?: "DEV"}-$gitHash"
        val date = git.exec(providers, "show", "-s", "--format=%ci", gitHash).get().trim()
        val gitBranch = git.exec(providers, "rev-parse", "--abbrev-ref", "HEAD").get().trim()
        attributes(
            "Main-Class" to "org.bukkit.craftbukkit.Main",
            "Implementation-Title" to "Lattice", // Purpur // Lattice
            "Implementation-Version" to implementationVersion,
            "Implementation-Vendor" to date,
            "Specification-Title" to "Lattice", // Purpur // Lattice
            "Specification-Version" to project.version,
            "Specification-Vendor" to "Lattice Team", // Purpur // Lattice
            "Brand-Id" to "latticemc:lattice", // Purpur // Lattice
            "Brand-Name" to "Lattice", // Purpur // Lattice
            "Build-Number" to (build ?: ""),
            "Build-Time" to buildTime.toString(),
            "Git-Branch" to gitBranch,
            "Git-Commit" to gitHash,
        )
        for (tld in setOf("net", "com", "org")) {
            attributes("$tld/bukkit", "Sealed" to true)
        }
    }
}

// Compile tests with -parameters for better junit parameterized test names

tasks.compileTestJava {
    options.compilerArgs.add("-parameters")
}

// Bump compile tasks to 1GB memory to avoid OOMs
tasks.withType<JavaCompile>().configureEach {
    options.forkOptions.memoryMaximumSize = "1G"
}

val scanJarForBadCalls by tasks.registering(io.papermc.paperweight.tasks.ScanJarForBadCalls::class) {
    badAnnotations.add("Lio/papermc/paper/annotation/DoNotUse;")
    jarToScan.set(tasks.jar.flatMap { it.archiveFile })
    classpath.from(configurations.compileClasspath)
}
tasks.check {
    dependsOn(scanJarForBadCalls)
}

// Use TCA for console improvements
tasks.jar {
    val archiveOperations = services.archiveOperations
    from(alsoShade.elements.map {
        it.map { f ->
            if (f.asFile.isFile) {
                archiveOperations.zipTree(f.asFile)
            } else {
                f.asFile
            }
        }
    })
}

tasks.test {
    include("**/**TestSuite.class")
    workingDir = temporaryDir
    useJUnitPlatform {
        forkEvery = 1
        excludeTags("Slow")
    }

    // Configure mockito agent that is needed in newer java versions
    val provider = objects.newInstance<MockitoAgentProvider>()
    provider.fileCollection.from(mockitoAgent)
    jvmArgumentProviders.add(provider)
}

val pathfinderCacheAllocationBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "测量寻路section缓存的冷热查询、饱和扫描和分配"
    dependsOn(tasks.testClasses)
    val baseline = providers.gradleProperty("pathfinderCacheBenchmarkBaseline")
    classpath = if (baseline.isPresent) files(baseline.get()) + sourceSets.test.get().runtimeClasspath
        else sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.bridge.PathfinderCacheAllocationBenchmark")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
    systemProperty("lattice.pathCacheBenchMode", if (baseline.isPresent) "baseline" else "fixed")
    systemProperty("lattice.pathCacheBenchReverse", providers.gradleProperty("pathfinderCacheBenchmarkReverse").getOrElse("false"))
    doFirst {
        if (baseline.isPresent) require(file(baseline.get()).resolve("com/latticemc/lattice/bridge/PathfinderTickStateCache.class").isFile) {
            "Baseline must contain the separately compiled PathfinderTickStateCache class"
        }
    }
}

val chunkReadBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "对照 Leaf 0253 适配和草块局部查询复用，独立 JVM 加载前后类"
    dependsOn(tasks.testClasses)
    val baseline = providers.gradleProperty("chunkReadBaseline")
    classpath = if (baseline.isPresent) files(baseline.get()) + sourceSets.test.get().runtimeClasspath else sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.world.ChunkReadBenchmark")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
    systemProperty("lattice.chunkReadMode", if (baseline.isPresent) "baseline" else "fixed")
    systemProperty("lattice.chunkReadReverse", providers.gradleProperty("chunkReadReverse").getOrElse("false"))
    systemProperty("lattice.chunkReadKnownChunk", providers.gradleProperty("chunkReadKnownChunk").getOrElse("false"))
    doFirst {
        if (baseline.isPresent) {
            listOf("net/minecraft/world/level/Level.class", "net/minecraft/world/level/block/SpreadingSnowyDirtBlock.class",
                "ca/spottedleaf/moonrise/patches/starlight/light/StarLightInterface.class").forEach { name ->
                require(file(baseline.get()).resolve(name).isFile) { "Baseline class missing: $name" }
            }
        }
    }
}

val chunkLookupBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "对照单项区块查询缓存；每个 JVM 只运行 original 或 cached 一种模式"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.util.ChunkCacheLookupBenchmark")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
    systemProperty("lattice.benchMode", providers.gradleProperty("benchMode").getOrElse("cached"))
}

val randomTickBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "对照原随机刻循环和逐 section 精确选择器，包含轻量方块回调"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.world.RandomTickBenchmark")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
    systemProperty("lattice.benchReverse", providers.gradleProperty("benchReverse").getOrElse("false"))
    systemProperty("lattice.randomBenchMode", providers.gradleProperty("randomBenchMode").getOrElse("exact"))
}

val entityVisibilityBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Benchmark the complete Java and JNI tracked-entity visibility wrappers"
    dependsOn(rootProject.tasks.named("buildLatticeNative"), tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.NativeEntityVisibilityBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(
        "--warmup=" + providers.gradleProperty("entityVisibilityBenchmarkWarmup").getOrElse("4"),
        "--samples=" + providers.gradleProperty("entityVisibilityBenchmarkSamples").getOrElse("9"),
        "--iterations=" + providers.gradleProperty("entityVisibilityBenchmarkIterations").getOrElse("0"),
        "--entities=" + providers.gradleProperty("entityVisibilityBenchmarkEntities").getOrElse("512,2048,8192"),
        "--players=" + providers.gradleProperty("entityVisibilityBenchmarkPlayers").getOrElse("16,30,64"),
    )
}

val entityVisibilityBufferBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Compare reusable heap arrays and direct buffers for the native entity visibility scan"
    dependsOn(rootProject.tasks.named("buildLatticeNative"), tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.NativeEntityVisibilityBufferBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Dlattice.verify=false")
    args(
        "--warmup=" + providers.gradleProperty("entityVisibilityBufferBenchmarkWarmup").getOrElse("5"),
        "--samples=" + providers.gradleProperty("entityVisibilityBufferBenchmarkSamples").getOrElse("11"),
        "--iterations=" + providers.gradleProperty("entityVisibilityBufferBenchmarkIterations").getOrElse("0"),
        "--entities=" + providers.gradleProperty("entityVisibilityBufferBenchmarkEntities").getOrElse("512,2048,8192"),
        "--players=" + providers.gradleProperty("entityVisibilityBufferBenchmarkPlayers").getOrElse("16,30,64,65,128"),
    )
}

val entityVisibilityEndToEndBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Benchmark tracked-entity visibility prefilter plus downstream update decisions"
    dependsOn(rootProject.tasks.named("buildLatticeNative"), tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.NativeEntityVisibilityEndToEndBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(
        "--warmup=" + providers.gradleProperty("entityVisibilityEndToEndBenchmarkWarmup").getOrElse("4"),
        "--samples=" + providers.gradleProperty("entityVisibilityEndToEndBenchmarkSamples").getOrElse("11"),
        "--iterations=" + providers.gradleProperty("entityVisibilityEndToEndBenchmarkIterations").getOrElse("0"),
        "--entities=" + providers.gradleProperty("entityVisibilityEndToEndBenchmarkEntities").getOrElse("512,2048,8192"),
        "--players=" + providers.gradleProperty("entityVisibilityEndToEndBenchmarkPlayers").getOrElse("16,30,64"),
    )
}

val aabbQueryBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Benchmark native vs Java AABB intersect scan (AoS/SoA) across entity/query counts"
    dependsOn(rootProject.tasks.named("buildLatticeNative"), tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.AabbQueryBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("lattice.aabbWarmup", providers.gradleProperty("aabbQueryBenchmarkWarmup").getOrElse("8"))
    systemProperty("lattice.aabbSamples", providers.gradleProperty("aabbQueryBenchmarkSamples").getOrElse("11"))
    systemProperty("lattice.aabbEntities", providers.gradleProperty("aabbQueryBenchmarkEntities").getOrElse("256,2048,8192"))
    systemProperty("lattice.aabbQueries", providers.gradleProperty("aabbQueryBenchmarkQueries").getOrElse("8,64"))
    systemProperty("lattice.aabbReverse", providers.gradleProperty("aabbQueryBenchmarkReverse").getOrElse("false"))
}

val pathfinderSearchBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Benchmark native pathfinder snapshot old-order vs fused cold search on a synthetic grid"
    dependsOn(rootProject.tasks.named("buildLatticeNative"), tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.PathfinderSearchBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("lattice.verify", providers.systemProperty("lattice.verify").getOrElse("false"))
    systemProperty("lattice.pathEntry", providers.gradleProperty("pathfinderSearchBenchmarkEntry").getOrElse("kernel"))
    systemProperty("lattice.pathWorld", providers.gradleProperty("pathfinderSearchBenchmarkWorld").getOrElse("serpentine"))
    systemProperty("lattice.pathLength", providers.gradleProperty("pathfinderSearchBenchmarkLength").getOrElse("long"))
    systemProperty("lattice.pathWarmup", providers.gradleProperty("pathfinderSearchBenchmarkWarmup").getOrElse("6"))
    systemProperty("lattice.pathSamples", providers.gradleProperty("pathfinderSearchBenchmarkSamples").getOrElse("11"))
    systemProperty("lattice.pathSizeX", providers.gradleProperty("pathfinderSearchBenchmarkSizeX").getOrElse("64"))
    systemProperty("lattice.pathSizeZ", providers.gradleProperty("pathfinderSearchBenchmarkSizeZ").getOrElse("64"))
    systemProperty("lattice.pathIterations", providers.gradleProperty("pathfinderSearchBenchmarkIterations").getOrElse("128"))
    systemProperty("lattice.pathReverse", providers.gradleProperty("pathfinderSearchBenchmarkReverse").getOrElse("false"))
}

val brainHotPathBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Micro-benchmark the three Brain hot-path changes (hasRequiredMemories cache, forget skip, Sensing generation set) old vs new"
    dependsOn(tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("net.minecraft.world.entity.ai.BrainHotPathBenchmark")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
    systemProperty("lattice.brainWarmup", providers.gradleProperty("brainHotPathWarmup").getOrElse("12"))
    systemProperty("lattice.brainSamples", providers.gradleProperty("brainHotPathSamples").getOrElse("15"))
    systemProperty("lattice.brainTicks", providers.gradleProperty("brainHotPathTicks").getOrElse("4000"))
    systemProperty("lattice.brainReverse", providers.gradleProperty("brainHotPathReverse").getOrElse("false"))
}

val pathfinderOptimizationBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Same-JVM ABBA comparison of isolated pathfinder optimizations"
    dependsOn(tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.PathfinderOptimizationBenchmark")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
    systemProperties(pathfinderSearchBenchmark.get().systemProperties)
    systemProperty("lattice.pathAuditMode", providers.gradleProperty("pathfinderAuditMode").getOrElse("masks"))
    systemProperty("lattice.pathAuditSizes", providers.gradleProperty("pathfinderAuditSizes").getOrElse("32,64,128,256"))
    systemProperty("lattice.pathAuditRounds", providers.gradleProperty("pathfinderAuditRounds").getOrElse("1"))
}

val pathfinderAuditParity by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Untimed full-coordinate parity using the existing audit fixtures"
    dependsOn(tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.PathfinderAuditParity")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
}

val brainMemoryWriteCensusReplay by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Replay the actual Brain census hooks in an isolated JVM"
    dependsOn(tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("net.minecraft.world.entity.ai.BrainMemoryWriteCensusReplay")
    workingDir = temporaryDir
    jvmArgs("-Xms1g", "-Xmx1g", "--enable-preview")
    systemProperty("lattice.brainMemoryWriteCensus",
        providers.gradleProperty("brainMemoryWriteCensusOutput").getOrElse(temporaryDir.resolve("census.csv").absolutePath))
}

val worldgenProfilerPushBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Benchmark eager versus lazy world-generation profiler scope names"
    dependsOn(tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.latticemc.lattice.nativelib.WorldgenProfilerPushBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    args(
        "--warmup=" + providers.gradleProperty("worldgenProfilerPushBenchmarkWarmup").getOrElse("5"),
        "--samples=" + providers.gradleProperty("worldgenProfilerPushBenchmarkSamples").getOrElse("11"),
        "--iterations=" + providers.gradleProperty("worldgenProfilerPushBenchmarkIterations").getOrElse("2000000"),
    )
}

val nativeDensityWorldgenBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Benchmark real Overworld NoiseChunk Java and native density wrappers"
    dependsOn(rootProject.tasks.named("buildLatticeNative"), tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("net.minecraft.world.level.levelgen.NativeDensityFunctionWorldgenBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Dlattice.nativeDensityFunctionGrid=true")
    if (providers.gradleProperty("nativeDensityWorldgenProfiling").getOrElse("false").toBoolean()) {
        args("--profiling")
    }
    if (providers.gradleProperty("nativeDensityWorldgenCoverageOnly").getOrElse("false").toBoolean()) {
        args("--coverage-only")
    }
    if (providers.gradleProperty("nativeDensityWorldgenVerifyOnly").getOrElse("false").toBoolean()) {
        args("--verify-only")
    }
    args(
        "--warmup=" + providers.gradleProperty("nativeDensityWorldgenBenchmarkWarmup").getOrElse("4"),
        "--samples=" + providers.gradleProperty("nativeDensityWorldgenBenchmarkSamples").getOrElse("9"),
        "--cold-samples=" + providers.gradleProperty("nativeDensityWorldgenBenchmarkColdSamples").getOrElse("3"),
        "--work-items=" + providers.gradleProperty("nativeDensityWorldgenBenchmarkWorkItems").getOrElse("1,2,4,6,8,16,32"),
        "--workers=" + providers.gradleProperty("nativeDensityWorldgenBenchmarkWorkers").getOrElse("1,2,4,6,8"),
    )
}

val nativeNoiseJniBenchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Benchmark Java scalar noise against existing single-point JNI wrappers"
    dependsOn(rootProject.tasks.named("buildLatticeNative"), tasks.processResources, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("net.minecraft.world.level.levelgen.synth.NativeNoiseJniBenchmark")
    workingDir = rootProject.layout.projectDirectory.asFile
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Dlattice.nativeScalarPerlin=false")
    args(
        "--warmup=" + providers.gradleProperty("nativeNoiseJniBenchmarkWarmup").getOrElse("5"),
        "--samples=" + providers.gradleProperty("nativeNoiseJniBenchmarkSamples").getOrElse("15"),
        "--target-points=" + providers.gradleProperty("nativeNoiseJniBenchmarkTargetPoints").getOrElse("100000"),
        "--heavy-target-points=" + providers.gradleProperty("nativeNoiseJniBenchmarkHeavyTargetPoints").getOrElse("5000"),
        "--counts=" + providers.gradleProperty("nativeNoiseJniBenchmarkCounts").getOrElse("1,8,49,245,2048"),
    )
}

val generatedDir: java.nio.file.Path = layout.projectDirectory.dir("../paper-server/src/generated/java").asFile.toPath() // Purpur
idea {
    module {
        generatedSourceDirs.add(generatedDir.toFile())
    }
}
sourceSets {
    main {
        java {
            srcDir(generatedDir)
        }
    }
}

fun TaskContainer.registerRunTask(
    name: String,
    block: JavaExec.() -> Unit
): TaskProvider<JavaExec> = register<JavaExec>(name) {
    group = "runs"
    mainClass.set("org.bukkit.craftbukkit.Main")
    standardInput = System.`in`
    workingDir = rootProject.layout.projectDirectory
        .dir(providers.gradleProperty("paper.runWorkDir").getOrElse("run"))
        .asFile
    javaLauncher.set(project.javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
        vendor.set(JvmVendorSpec.JETBRAINS)
    })
    jvmArgs("-XX:+AllowEnhancedClassRedefinition")

    if (rootProject.childProjects["test-plugin"] != null) {
        val testPluginJar = rootProject.project(":test-plugin").tasks.jar.flatMap { it.archiveFile }
        inputs.file(testPluginJar)
        args("-add-plugin=${testPluginJar.get().asFile.absolutePath}")
    }

    args("--nogui")
    systemProperty("net.kyori.adventure.text.warnWhenLegacyFormattingDetected", true)
    if (providers.gradleProperty("paper.runDisableWatchdog").getOrElse("false") == "true") {
        systemProperty("disable.watchdog", true)
    }
    systemProperty("io.papermc.paper.suppress.sout.nags", true)

    val memoryGb = providers.gradleProperty("paper.runMemoryGb").getOrElse("2")
    minHeapSize = "${memoryGb}G"
    maxHeapSize = "${memoryGb}G"

    doFirst {
        workingDir.mkdirs()
    }

    block(this)
}

tasks.registerRunTask("runServer") {
    description = "Spin up a test server from the Mojang mapped server jar"
    classpath(tasks.includeMappings.flatMap { it.outputJar })
    classpath(configurations.runtimeClasspath)
}

tasks.registerRunTask("runReobfServer") {
    description = "Spin up a test server from the reobfJar output jar"
    classpath(tasks.reobfJar.flatMap { it.outputJar })
    classpath(configurations.runtimeClasspath)
}

tasks.registerRunTask("runDevServer") {
    description = "Spin up a test server without assembling a jar"
    classpath(sourceSets.main.map { it.runtimeClasspath })
}

tasks.registerRunTask("runBundler") {
    description = "Spin up a test server from the Mojang mapped bundler jar"
    classpath(tasks.createMojmapBundlerJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}
tasks.registerRunTask("runReobfBundler") {
    description = "Spin up a test server from the reobf bundler jar"
    classpath(tasks.createReobfBundlerJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}
tasks.registerRunTask("runPaperclip") {
    description = "Spin up a test server from the Mojang mapped Paperclip jar"
    classpath(tasks.createMojmapPaperclipJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}
tasks.registerRunTask("runReobfPaperclip") {
    description = "Spin up a test server from the reobf Paperclip jar"
    classpath(tasks.createReobfPaperclipJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}

/* fill { // Purpur - we don't use fill
    project("paper")
    versionFamily(paperweight.minecraftVersion.map { it.split(".", "-").takeWhile { part -> part.toIntOrNull() != null }.take(2).joinToString(".") })
    version(paperweight.minecraftVersion)

    build {
        channel = BuildChannel.STABLE

        downloads {
            register("server:default") {
                file = tasks.createMojmapPaperclipJar.flatMap { it.outputZip }
                nameResolver.set { project, _, version, build -> "$project-$version-$build.jar" }
            }
        }
    }
} */ // Purpur - we don't use fill

// tasks.register("rebuildMinecraftSourcesWithGit") {
//     group = "temp"
//
//     val patchDir = project.rootDir.resolve("purpur-server/minecraft-patches/sources").convertToPath().cleanDir()
//     val inputDir = this.project.rootDir.resolve("purpur-server/src/minecraft/java").convertToPath()
//
//     val git = Git(inputDir)
//     git("stash", "push").executeSilently(silenceErr = true)
//     git("checkout", "file").executeSilently(silenceErr = true)
//
//     rebuildWithGit(git, patchDir)
// }
//
// private fun rebuildWithGit(
//     git: Git,
//     patchDir: java.nio.file.Path
// ): Int {
//     val files = git("diff-tree", "--name-only", "--no-commit-id", "-r", "HEAD").getText().split("\n")
//     files.parallelStream().forEach { filename ->
//         if (filename.isBlank()) return@forEach
//         val patch = git(
//             "format-patch",
//             "--diff-algorithm=myers",
//             "--full-index",
//             "--no-signature",
//             "--no-stat",
//             "--no-numbered",
//             "-1",
//             "HEAD",
//             "--stdout",
//             filename
//         ).getText()
//         val patchFile = patchDir.resolve("$filename.patch")
//         patchFile.createParentDirectories()
//         patchFile.writeText(patch)
//     }
//
//     return files.size
// }
