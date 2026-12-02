package com.weatherwidget.test

import com.weatherwidget.test.LongWorkStealingFixtures.AbstractLongBase
import com.weatherwidget.test.LongWorkStealingFixtures.InheritsLong
import com.weatherwidget.test.LongWorkStealingFixtures.LongA
import com.weatherwidget.test.LongWorkStealingFixtures.LongB
import com.weatherwidget.test.LongWorkStealingFixtures.LongE
import com.weatherwidget.test.LongWorkStealingFixtures.NotLong
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder
import org.junit.runner.Description
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener
import org.junit.runner.notification.RunNotifier
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** The Long bucket's work-stealing runner (LongWorkStealingSuite.kt) run against fixture classes. */
@Category(ShortDuration::class)
class LongWorkStealingTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before
    fun resetRuns() = LongWorkStealingFixtures.runs.clear()

    private class Recorder : RunListener() {
        val finished: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val failures: MutableList<Failure> = Collections.synchronizedList(mutableListOf())

        override fun testFinished(description: Description) {
            finished += "${description.className}#${description.methodName}"
        }

        override fun testFailure(failure: Failure) {
            failures += failure
        }
    }

    @Test
    fun `parallel claimers run every Long class exactly once between them`() {
        val claimDir = tmp.newFolder("claims")
        val order = LongWorkStealing.claimOrder(LongWorkStealingFixtures.longClasses, emptyMap())
        val claimers = 4
        val start = CountDownLatch(1)
        val recorders = List(claimers) { Recorder() }
        val pool = Executors.newFixedThreadPool(claimers)
        val ran = (0 until claimers).map { i ->
            pool.submit<List<Pair<String, Double>>> {
                val notifier = RunNotifier().apply { addListener(recorders[i]) }
                start.await()
                LongWorkStealing.runClaimed(order, claimDir, notifier)
            }
        }
        start.countDown()
        val perClaimer = ran.map { it.get(30, TimeUnit.SECONDS).map { (name, _) -> name } }
        pool.shutdown()
        println("LongWorkStealingTest claims per claimer: ${perClaimer.map { it.map { n -> n.substringAfterLast('$') } }}")

        val all = perClaimer.flatten()
        assertEquals("each class claimed by exactly one claimer", all.size, all.toSet().size)
        assertEquals(LongWorkStealingFixtures.longClasses.map { it.name }.toSet(), all.toSet())
        assertEquals(
            "each class's tests ran once in total",
            LongWorkStealingFixtures.longClasses.associate { it.name to 1 },
            LongWorkStealingFixtures.runs.mapValues { it.value.get() },
        )
        assertTrue("no failures: ${recorders.flatMap { it.failures }}", recorders.all { it.failures.isEmpty() })
        // Reported under the real class names, so Gradle writes one XML per class, not per suite.
        assertTrue(recorders.flatMap { it.finished }.contains("${LongE::class.java.name}#runsAgain"))
    }

    @Test
    fun `a claim left in the directory skips that class`() {
        val claimDir = tmp.newFolder("claims")
        assertTrue(LongWorkStealing.claim(claimDir, LongA::class.java.name))

        val ran = LongWorkStealing.runClaimed(listOf(LongA::class.java, LongB::class.java), claimDir, RunNotifier())

        assertEquals(listOf(LongB::class.java.name), ran.map { it.first })
        assertNull("LongA never ran", LongWorkStealingFixtures.runs[LongA::class.java.name])
    }

    @Test
    fun `only concrete LongDuration classes are candidates, inherited category included`() {
        assertNotNull(LongWorkStealing.longCandidateOrNull(LongA::class.java))
        assertNotNull("@Category is inherited", LongWorkStealing.longCandidateOrNull(InheritsLong::class.java))
        assertNull(LongWorkStealing.longCandidateOrNull(AbstractLongBase::class.java))
        assertNull(LongWorkStealing.longCandidateOrNull(NotLong::class.java))
        assertNull(LongWorkStealing.longCandidateOrNull(String::class.java))
    }

    @Test
    fun `class names come from dirs and jars, skipping nested classes`() {
        val dir = tmp.newFolder("classes")
        File(dir, "a/b").mkdirs()
        File(dir, "a/b/Foo.class").writeText("")
        File(dir, "a/b/Foo\$Bar.class").writeText("")
        File(dir, "a/b/notes.txt").writeText("")
        val jar = tmp.newFile("classes.jar")
        JarOutputStream(jar.outputStream()).use { out ->
            out.putNextEntry(JarEntry("c/Baz.class"))
            out.closeEntry()
            out.putNextEntry(JarEntry("c/Baz\$1.class"))
            out.closeEntry()
        }

        assertEquals(listOf("a.b.Foo", "c.Baz"), LongWorkStealing.classNames(listOf(dir, jar, File(dir, "missing"))).sorted())
    }

    @Test
    fun `learned durations order claims longest first with unknown classes ahead`() {
        val durationsDir = tmp.newFolder("durations")
        val a = LongA::class.java.name
        val b = LongB::class.java.name
        LongWorkStealing.writeDurations(durationsDir, "Suite1", listOf(a to 1.0, b to 9.0), stamp = 1_000)
        // A newer run measured LongA on another suite: the newest figure wins.
        LongWorkStealing.writeDurations(durationsDir, "Suite2", listOf(a to 20.0), stamp = 2_000)

        val known = LongWorkStealing.readDurations(durationsDir)
        assertEquals(mapOf(a to 20.0, b to 9.0), known)

        val order = LongWorkStealing.claimOrder(listOf(LongB::class.java, LongA::class.java, LongE::class.java), known)
        assertEquals(listOf(LongE::class.java, LongA::class.java, LongB::class.java), order)
    }
}
