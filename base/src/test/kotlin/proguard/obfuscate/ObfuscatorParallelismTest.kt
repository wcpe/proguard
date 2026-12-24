package proguard.obfuscate

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import proguard.AppView
import proguard.classfile.ClassPool
import proguard.classfile.Clazz
import proguard.classfile.LibraryClass
import proguard.classfile.ProgramClass
import proguard.classfile.io.ProgramClassWriter
import proguard.classfile.visitor.ClassVisitor
import proguard.io.ExtraDataEntryNameMap
import proguard.mark.Marker
import proguard.resources.file.ResourceFilePool
import proguard.testutils.ClassPoolBuilder
import proguard.testutils.JavaSource
import proguard.testutils.KotlinSource
import proguard.testutils.TestSource
import testutils.asConfiguration
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class ObfuscatorParallelismTest : FreeSpec({

    "并行混淆与串行混淆生成逐字节一致的 Java 程序类" {
        val source =
            JavaSource(
                "FixtureEntry.java",
                """
                import java.util.ArrayList;
                import java.util.List;

                class FixtureEntry {
                    public static void main(String[] arguments) {
                        Worker worker = new Worker();
                        Runnable callback = () -> worker.touch();
                        callback.run();
                        System.out.println(worker.run(3) + Mode.FAST.offset());
                    }

                    static class Nested {
                        static List<String> names(String prefix) {
                            List<String> names = new ArrayList<String>();
                            names.add(prefix + Mode.SLOW.name().toLowerCase());
                            return names;
                        }
                    }
                }

                class Worker {
                    private final Helper helper = new Helper();

                    int run(int input) {
                        return helper.twice(input) + FixtureEntry.Nested.names("worker").size();
                    }

                    void touch() {
                        helper.reset();
                    }
                }

                class Helper {
                    private int state;

                    int twice(int input) {
                        state += input;
                        return state * 2;
                    }

                    void reset() {
                        state = 0;
                    }
                }

                enum Mode {
                    FAST(1),
                    SLOW(2);

                    private final int offset;

                    Mode(int offset) {
                        this.offset = offset;
                    }

                    int offset() {
                        return offset;
                    }
                }
                """.trimIndent(),
            )

        assertSerialAndParallelIdentical(source)
    }

    "并行混淆与串行混淆生成逐字节一致的 Kotlin 程序类" {
        val source =
            KotlinSource(
                "FixtureEntry.kt",
                """
                class FixtureEntry {
                    companion object {
                        @JvmStatic
                        fun main(arguments: Array<String>) {
                            runWorker(Worker())
                        }
                    }
                }

                private fun runWorker(worker: Worker?) {
                    val checkedWorker = requireNotNull(worker)
                    checkedWorker.touch()
                    println(checkedWorker.run(3) + Mode.FAST.offset)
                }

                class Worker {
                    private val helper = Helper()

                    fun run(input: Int): Int = helper.twice(input) + names("worker").size

                    fun touch() = helper.reset()

                    private fun names(prefix: String): List<String> =
                        listOf(prefix + Mode.SLOW.name.lowercase())
                }

                class Helper {
                    private var state = 0

                    fun twice(input: Int): Int {
                        state += input
                        return state * 2
                    }

                    fun reset() {
                        state = 0
                    }
                }

                enum class Mode(val offset: Int) {
                    FAST(1),
                    SLOW(2),
                }
                """.trimIndent(),
            )

        assertSerialAndParallelIdentical(source)
    }

    "并行混淆与串行混淆在混合 Java/Kotlin 类池中生成逐字节一致的程序类" {
        val javaSource =
            JavaSource(
                "FixtureEntry.java",
                """
                class FixtureEntry {
                    public static void main(String[] arguments) {
                        System.out.println(describe(new KotlinFixture("fixture")));
                    }

                    static String describe(KotlinFixture fixture) {
                        return fixture.getDisplayName() + KotlinFixture.OWNER;
                    }
                }
                """.trimIndent(),
            )
        val kotlinSource =
            KotlinSource(
                "KotlinFixture.kt",
                """
                class KotlinFixture(val displayName: String) {
                    companion object {
                        const val OWNER: String = "-owner"
                    }
                }
                """.trimIndent(),
            )

        assertSerialAndParallelIdentical(javaSource, kotlinSource)
    }
})

private fun assertSerialAndParallelIdentical(vararg sources: TestSource) {
    val serialClasses = obfuscateProgramClasses(sources, parallelClassVisits = false)
    val parallelClasses = obfuscateProgramClasses(sources, parallelClassVisits = true)

    serialClasses.keys shouldBe parallelClasses.keys
    serialClasses.forEach { (className, serialBytes) ->
        parallelClasses[className] shouldBe serialBytes
    }
}

private fun obfuscateProgramClasses(
    sources: Array<out TestSource>,
    parallelClassVisits: Boolean,
): Map<String, ByteArray> {
    val (programClassPool, libraryClassPool) = ClassPoolBuilder.fromSource(*sources)
    val keepAttributes =
        listOf(
            "RuntimeVisibleAnnotations",
            "RuntimeInvisibleAnnotations",
            "InnerClasses",
            "EnclosingMethod",
            "Signature",
            "LocalVariableTable",
            "LocalVariableTypeTable",
        ).joinToString(",")
    val configuration =
        """
        -dontnote
        -dontwarn
        -keep class FixtureEntry { public static void main(java.lang.String[]); }
        -keepattributes $keepAttributes
        -keepparameternames
        """.trimIndent().asConfiguration().also { configuration ->
            configuration.keepKotlinMetadata = true
        }
    // testFixtures 的 library pool 不会初始化 library Kotlin metadata 的成员引用；本测试只比较程序类混淆，
    // 与既有 metadata 回归测试一样剥离这些未初始化 metadata，避免触发 Marker 的无关空引用。
    libraryClassPool.classesAccept(
        object : ClassVisitor {
            override fun visitAnyClass(clazz: Clazz) = Unit

            override fun visitLibraryClass(libraryClass: LibraryClass) {
                libraryClass.kotlinMetadata = null
            }
        },
    )
    val appView = AppView(programClassPool, libraryClassPool, ResourceFilePool(), ExtraDataEntryNameMap())

    withParallelThreadCount(parallelClassVisits) {
        Marker(configuration).execute(appView)
        ObfuscationPreparation(configuration).execute(appView)
        Obfuscator(configuration, parallelClassVisits).execute(appView)
    }

    return sortedProgramClasses(programClassPool).associate { it.name to serializedClass(it) }
}

private inline fun <T> withParallelThreadCount(enabled: Boolean, action: () -> T): T {
    if (!enabled) {
        return action()
    }
    val previousThreads = System.getProperty("parallel.threads")
    System.setProperty("parallel.threads", "4")
    return try {
        action()
    } finally {
        if (previousThreads == null) {
            System.clearProperty("parallel.threads")
        } else {
            System.setProperty("parallel.threads", previousThreads)
        }
    }
}

private fun sortedProgramClasses(programClassPool: ClassPool): List<ProgramClass> =
    programClassPool.classes()
        .filterIsInstance<ProgramClass>()
        .sortedBy(Clazz::getName)

private fun serializedClass(programClass: ProgramClass): ByteArray {
    val output = ByteArrayOutputStream()
    programClass.accept(ProgramClassWriter(DataOutputStream(output)))
    return output.toByteArray()
}
