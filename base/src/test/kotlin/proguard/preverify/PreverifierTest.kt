package proguard.preverify

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import proguard.AppView
import proguard.Configuration
import proguard.classfile.ClassPool
import proguard.classfile.Clazz
import proguard.classfile.ProgramClass
import proguard.classfile.VersionConstants
import proguard.classfile.attribute.visitor.AllAttributeVisitor
import proguard.classfile.io.ProgramClassWriter
import proguard.classfile.visitor.AllMethodVisitor
import proguard.classfile.visitor.ClassVersionFilter
import proguard.io.ExtraDataEntryNameMap
import proguard.resources.file.ResourceFilePool
import proguard.testutils.ClassPoolBuilder
import proguard.testutils.JavaSource
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class PreverifierTest : FreeSpec({

    "并行预验证与串行预验证生成逐字节一致的类" {
        val source =
            JavaSource(
                "Alpha.java",
                """
                class Alpha {
                    static int branch(int value) {
                        int total = 0;
                        for (int index = 0; index < value; index++) {
                            try {
                                if ((index & 1) == 0) {
                                    total += Integer.parseInt("1");
                                } else {
                                    total += Beta.twice(index);
                                }
                            } catch (RuntimeException exception) {
                                total--;
                            }
                        }
                        return total;
                    }
                }

                class Beta {
                    static int twice(int value) {
                        return value * 2;
                    }
                }
                """.trimIndent(),
            )

        val (serialPool, _) = ClassPoolBuilder.fromSource(source)
        val (parallelPool, _) = ClassPoolBuilder.fromSource(source)

        preverifySerial(serialPool)
        preverifyParallel(parallelPool)

        val serialClasses = sortedProgramClasses(serialPool)
        val parallelClasses = sortedProgramClasses(parallelPool)
        serialClasses.map { it.name } shouldBe parallelClasses.map { it.name }
        serialClasses.zip(parallelClasses).forEach { (serialClass, parallelClass) ->
            serializedClass(serialClass) shouldBe serializedClass(parallelClass)
        }
    }
})

private fun preverifySerial(programClassPool: ClassPool) {
    val configuration = Configuration()
    programClassPool.classesAccept(
        ClassVersionFilter(
            VersionConstants.CLASS_VERSION_1_6,
            AllMethodVisitor(
                AllAttributeVisitor(
                    CodePreverifier(configuration.microEdition),
                ),
            ),
        ),
    )
}

private fun preverifyParallel(programClassPool: ClassPool) {
    val previousThreads = System.getProperty("parallel.threads")
    System.setProperty("parallel.threads", "4")
    try {
        Preverifier(Configuration()).execute(
            AppView(programClassPool, ClassPool(), ResourceFilePool(), ExtraDataEntryNameMap()),
        )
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
