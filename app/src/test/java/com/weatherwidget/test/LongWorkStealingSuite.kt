package com.weatherwidget.test

import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category
import org.junit.runner.Description
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.junit.runner.Runner
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunNotifier
import java.io.File
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.jar.JarFile

/*
 * Work-stealing runner for the Long unit-test bucket (performance/261201-long-unit-test-shard-balancing.md).
 *
 * Gradle deals test classes to forks round-robin when it scans them and never rebalances: on
 * 2026-12-01 one fork ran alone for the last 60 s of a 151 s Long run. Instead, testLongDebugUnitTest
 * runs only these four suites, one per fork. Each suite walks every LongDuration class and claims it
 * with an atomic createNewFile in a per-run claim directory: the first fork to claim a class runs it,
 * the rest skip it without reporting anything. A fork that is free, or fast, simply claims more.
 *
 * Claim order is longest-first by the durations the previous run measured (unknown classes first),
 * so the last classes claimed are short. Those durations live under build/ and are read here at
 * run time, not declared to Gradle, so learning them never invalidates the task's cache.
 *
 * Outside testLongDebugUnitTest (no claim-dir property) the suites run nothing.
 */
@RunWith(LongWorkStealingRunner::class)
class LongWorkStealingSuite1

@RunWith(LongWorkStealingRunner::class)
class LongWorkStealingSuite2

@RunWith(LongWorkStealingRunner::class)
class LongWorkStealingSuite3

@RunWith(LongWorkStealingRunner::class)
class LongWorkStealingSuite4

class LongWorkStealingRunner(private val suiteClass: Class<*>) : Runner() {
    override fun getDescription(): Description = Description.createSuiteDescription(suiteClass)

    override fun run(notifier: RunNotifier) {
        val claimDir = System.getProperty(CLAIM_DIR_PROPERTY)?.let(::File) ?: return
        val classDirs = System.getProperty(CLASS_DIRS_PROPERTY).orEmpty()
            .split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)
        val durationsDir = File(System.getProperty(DURATIONS_DIR_PROPERTY))
        claimDir.mkdirs()
        durationsDir.mkdirs()

        val known = LongWorkStealing.readDurations(durationsDir)
        val candidates = LongWorkStealing.classNames(classDirs).mapNotNull { name ->
            LongWorkStealing.loadCandidate(name, suiteClass.classLoader, claimDir, notifier)
        }
        val started = System.nanoTime()
        val ran = LongWorkStealing.runClaimed(LongWorkStealing.claimOrder(candidates, known), claimDir, notifier)
        LongWorkStealing.writeDurations(durationsDir, suiteClass.simpleName, ran)
        println(
            "LONG_WORK_STEALING suite=${suiteClass.simpleName} classes=${ran.size}/${candidates.size} " +
                "busy=${String.format(Locale.ROOT, "%.1f", (System.nanoTime() - started) / 1e9)}s " +
                "learned=${candidates.count { it.name in known }}",
        )
    }

    companion object {
        const val CLAIM_DIR_PROPERTY = "weatherwidget.longTests.claimDir"
        const val CLASS_DIRS_PROPERTY = "weatherwidget.longTests.classDirs"
        const val DURATIONS_DIR_PROPERTY = "weatherwidget.longTests.durationsDir"
    }
}

/** The runner's steps, separate so LongWorkStealingTest can drive them with fixture classes. */
internal object LongWorkStealing {
    /** A concrete class whose (possibly inherited) @Category includes LongDuration, or null. */
    fun longCandidateOrNull(cls: Class<*>): Class<*>? {
        if (cls.isInterface || Modifier.isAbstract(cls.modifiers)) return null
        val category = cls.getAnnotation(Category::class.java) ?: return null
        return cls.takeIf { category.value.any { it == LongDuration::class } }
    }

    /** As [longCandidateOrNull] by name. A class that fails to load is reported once (claimed), never dropped. */
    fun loadCandidate(name: String, loader: ClassLoader, claimDir: File, notifier: RunNotifier): Class<*>? {
        val cls =
            try {
                Class.forName(name, false, loader)
            } catch (e: Throwable) {
                if (claim(claimDir, name)) {
                    val description = Description.createTestDescription(name, "classLoad")
                    notifier.fireTestStarted(description)
                    notifier.fireTestFailure(Failure(description, e))
                    notifier.fireTestFinished(description)
                }
                return null
            }
        return longCandidateOrNull(cls)
    }

    /** Longest first by [known] seconds; unknown classes first of all, by test count then name. */
    fun claimOrder(candidates: List<Class<*>>, known: Map<String, Double>): List<Class<*>> =
        candidates.sortedWith(
            compareByDescending<Class<*>> { known[it.name] ?: Double.MAX_VALUE }
                .thenByDescending { cls -> runCatching { cls.methods.count { it.isAnnotationPresent(org.junit.Test::class.java) } }.getOrDefault(0) }
                .thenBy { it.name },
        )

    /** Runs every class in [order] that this caller claims first; returns (class, seconds) for each one run. */
    fun runClaimed(order: List<Class<*>>, claimDir: File, notifier: RunNotifier): List<Pair<String, Double>> {
        val ran = mutableListOf<Pair<String, Double>>()
        for (cls in order) {
            if (!claim(claimDir, cls.name)) continue
            val start = System.nanoTime()
            Request.aClass(cls).runner.run(notifier)
            ran += cls.name to (System.nanoTime() - start) / 1e9
        }
        return ran
    }

    /** Atomic across fork JVMs (and threads): exactly one createNewFile call per name succeeds. */
    fun claim(claimDir: File, className: String): Boolean = File(claimDir, className).createNewFile()

    /** Top-level class names in the test class dirs and jars (AGP's ASM transform emits both). */
    fun classNames(classDirs: List<File>): List<String> =
        classDirs.flatMap { root ->
            when {
                root.isDirectory ->
                    root.walkTopDown()
                        .filter { it.isFile }
                        .map { it.relativeTo(root).path.replace(File.separatorChar, '/') }
                        .toList()
                root.isFile && root.name.endsWith(".jar") ->
                    JarFile(root).use { jar -> jar.entries().asSequence().map { it.name }.toList() }
                else -> emptyList()
            }
        }
            .filter { it.endsWith(".class") && '$' !in it.substringAfterLast('/') }
            .map { it.removeSuffix(".class").replace('/', '.') }
            .distinct()

    /** Newest measured seconds per class across every suite's file. */
    fun readDurations(dir: File): Map<String, Double> {
        val newest = mutableMapOf<String, Pair<Long, Double>>()
        dir.listFiles { f -> f.name.endsWith(".tsv") }.orEmpty().forEach { file ->
            file.readLines().forEach { line ->
                val parts = line.split('\t')
                if (parts.size != 3) return@forEach
                val stamp = parts[0].toLongOrNull() ?: return@forEach
                val seconds = parts[2].toDoubleOrNull() ?: return@forEach
                if ((newest[parts[1]]?.first ?: Long.MIN_VALUE) < stamp) newest[parts[1]] = stamp to seconds
            }
        }
        return newest.mapValues { it.value.second }
    }

    /** One file per suite, rewritten each run: together the suites cover every class that ran. */
    fun writeDurations(dir: File, suiteName: String, ran: List<Pair<String, Double>>, stamp: Long = System.currentTimeMillis()) {
        val tmp = File(dir, "$suiteName.tsv.tmp")
        tmp.writeText(ran.joinToString("") { (name, seconds) -> "$stamp\t$name\t${String.format(Locale.ROOT, "%.2f", seconds)}\n" })
        if (!tmp.renameTo(File(dir, "$suiteName.tsv"))) {
            System.err.println("LONG_WORK_STEALING could not save durations to $dir")
        }
    }
}
