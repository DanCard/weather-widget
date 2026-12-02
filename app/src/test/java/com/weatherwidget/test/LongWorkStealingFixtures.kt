package com.weatherwidget.test

import com.weatherwidget.test.category.LongDuration
import org.junit.Test
import org.junit.experimental.categories.Category
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test classes for LongWorkStealingTest. Nested (`$` in the class name), so the real work-stealing
 * suites never claim them, and outside the Short/Medium buckets by category. A plain
 * testDebugUnitTest run executes them harmlessly.
 */
object LongWorkStealingFixtures {
    val runs = ConcurrentHashMap<String, AtomicInteger>()

    private fun record(cls: Class<*>) {
        runs.computeIfAbsent(cls.name) { AtomicInteger() }.incrementAndGet()
        Thread.sleep(5) // long enough for parallel claimers to overlap
    }

    @Category(LongDuration::class)
    class LongA { @Test fun runs() = record(javaClass) }

    @Category(LongDuration::class)
    class LongB { @Test fun runs() = record(javaClass) }

    @Category(LongDuration::class)
    class LongC { @Test fun runs() = record(javaClass) }

    @Category(LongDuration::class)
    class LongD { @Test fun runs() = record(javaClass) }

    @Category(LongDuration::class)
    class LongE {
        @Test fun runs() = record(javaClass)

        @Test fun runsAgain() = Unit
    }

    @Category(LongDuration::class)
    abstract class AbstractLongBase

    class InheritsLong : AbstractLongBase() { @Test fun runs() = record(javaClass) }

    /** A category no bucket includes, so NotLong never runs in a bucket either. */
    interface NotABucket

    @Category(NotABucket::class)
    class NotLong { @Test fun runs() = record(javaClass) }

    val longClasses: List<Class<*>> =
        listOf(LongA::class.java, LongB::class.java, LongC::class.java, LongD::class.java, LongE::class.java, InheritsLong::class.java)
}
