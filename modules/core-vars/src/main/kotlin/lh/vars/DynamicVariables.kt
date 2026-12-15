package lh.vars

import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

/**
 * Dynamic variables (`{{$guid}}`, `{{$timestamp}}`, ...) with Postman-compatible names (FR-ENV-04).
 * Randomness and time are injectable so runs are reproducible with `--seed` (NFR-10).
 */
open class DynamicVariables(
    private val random: Random = Random.Default,
    private val clock: Clock = Clock.systemUTC(),
) {
    constructor(seed: Long, clock: Clock = Clock.systemUTC()) : this(Random(seed), clock)

    /** @return value for `$name`, or null if the dynamic variable is unknown. */
    open fun value(name: String): String? = generators[name]?.invoke(this)

    open fun names(): Set<String> = generators.keys

    private fun uuid(): String {
        val hi = (random.nextLong() and -0xf001L) or 0x4000L // version 4
        val lo = (random.nextLong() and 0x3fffffffffffffffL) or Long.MIN_VALUE // variant 10
        return UUID(hi, lo).toString()
    }

    private fun <T> pick(list: List<T>): T = list[random.nextInt(list.size)]
    private fun alnum(n: Int): String = buildString { repeat(n) { append(ALNUM[random.nextInt(ALNUM.length)]) } }
    private fun hex(n: Int): String = buildString { repeat(n) { append("0123456789abcdef"[random.nextInt(16)]) } }
    private fun now(): Instant = clock.instant()

    companion object {
        private const val ALNUM = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        private val FIRST = listOf("Ada", "Alan", "Grace", "Linus", "Margaret", "Dennis", "Barbara", "Edsger", "Hedy", "Ken")
        private val LAST = listOf("Lovelace", "Turing", "Hopper", "Torvalds", "Hamilton", "Ritchie", "Liskov", "Dijkstra", "Lamarr", "Thompson")
        private val WORDS = listOf("lorem", "ipsum", "dolor", "sit", "amet", "consectetur", "adipiscing", "elit", "sed", "do", "eiusmod", "tempor")
        private val CITIES = listOf("Lisbon", "Oslo", "Kyoto", "Quito", "Nairobi", "Lima", "Hanoi", "Prague")
        private val COUNTRIES = listOf("Portugal", "Norway", "Japan", "Ecuador", "Kenya", "Peru", "Vietnam", "Czechia")
        private val COMPANIES = listOf("Acme", "Globex", "Initech", "Umbrella", "Hooli", "Stark", "Wayne", "Wonka")
        private val TLDS = listOf("com", "net", "org", "io", "dev")
        private val COLORS = listOf("red", "green", "blue", "yellow", "orange", "purple", "black", "white")

        private val generators: Map<String, (DynamicVariables) -> String> = linkedMapOf(
            "\$guid" to { d -> d.uuid() },
            "\$randomUUID" to { d -> d.uuid() },
            "\$timestamp" to { d -> d.now().epochSecond.toString() },
            "\$isoTimestamp" to { d -> d.now().toString() },
            "\$randomInt" to { d -> d.random.nextInt(0, 1001).toString() },
            "\$randomAlphaNumeric" to { d -> d.alnum(1) },
            "\$randomBoolean" to { d -> d.random.nextBoolean().toString() },
            "\$randomColor" to { d -> d.pick(COLORS) },
            "\$randomHexColor" to { d -> "#" + d.hex(6) },
            "\$randomFirstName" to { d -> d.pick(FIRST) },
            "\$randomLastName" to { d -> d.pick(LAST) },
            "\$randomFullName" to { d -> d.pick(FIRST) + " " + d.pick(LAST) },
            "\$randomUserName" to { d -> d.pick(FIRST).lowercase() + d.random.nextInt(10, 100) },
            "\$randomEmail" to { d -> d.pick(FIRST).lowercase() + "." + d.pick(LAST).lowercase() + d.random.nextInt(10, 100) + "@example.com" },
            "\$randomPhoneNumber" to { d -> "%03d-%03d-%04d".format(d.random.nextInt(200, 1000), d.random.nextInt(200, 1000), d.random.nextInt(10000)) },
            "\$randomIP" to { d -> (1..4).joinToString(".") { d.random.nextInt(1, 255).toString() } },
            "\$randomIPV6" to { d -> (1..8).joinToString(":") { d.hex(4) } },
            "\$randomMACAddress" to { d -> (1..6).joinToString(":") { d.hex(2) } },
            "\$randomDomainName" to { d -> d.pick(WORDS) + "." + d.pick(TLDS) },
            "\$randomUrl" to { d -> "https://" + d.pick(WORDS) + "." + d.pick(TLDS) + "/" + d.pick(WORDS) },
            "\$randomWord" to { d -> d.pick(WORDS) },
            "\$randomLoremWord" to { d -> d.pick(WORDS) },
            "\$randomLoremSentence" to { d ->
                (1..d.random.nextInt(5, 10)).joinToString(" ") { d.pick(WORDS) }.replaceFirstChar { it.uppercase() } + "."
            },
            "\$randomPassword" to { d -> d.alnum(16) },
            "\$randomCity" to { d -> d.pick(CITIES) },
            "\$randomCountry" to { d -> d.pick(COUNTRIES) },
            "\$randomCompanyName" to { d -> d.pick(COMPANIES) + " " + d.pick(listOf("Inc", "LLC", "Group", "Labs")) },
            "\$randomPrice" to { d -> "%d.%02d".format(d.random.nextInt(1, 1000), d.random.nextInt(100)) },
            "\$randomDateFuture" to { d -> d.now().plusSeconds(d.random.nextLong(86_400, 31_536_000)).toString() },
            "\$randomDatePast" to { d -> d.now().minusSeconds(d.random.nextLong(86_400, 31_536_000)).toString() },
            "\$randomDateRecent" to { d -> d.now().minusSeconds(d.random.nextLong(0, 86_400)).toString() },
        )
    }
}

/**
 * Pins every dynamic value to the first one generated for its name, so that everything that shares this instance (the
 * pre-request script, the interpolated request, the post-response script and the tests of ONE request execution) sees the
 * same `{{$guid}}`. A new request execution creates a new instance (FR-ENV-13, FR-JS-14).
 */
class PinnedDynamics(private val inner: DynamicVariables) : DynamicVariables() {
    private val pinned = HashMap<String, String?>()
    override fun value(name: String): String? = synchronized(pinned) {
        if (!pinned.containsKey(name)) pinned[name] = inner.value(name)
        pinned[name]
    }
    override fun names(): Set<String> = inner.names()
}
