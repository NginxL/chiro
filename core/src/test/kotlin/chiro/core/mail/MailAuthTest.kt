package chiro.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A provider's verdict on a mail's sender, read from its header, and what a sender can do about it: nothing. */
class MailAuthTest {
    private val provider = "mx.postfach.example"
    private val domain = "stadtwerke-musterstadt.example"
    private val from = "rechnung@$domain"

    private fun verified(
        vararg headers: String,
        authserv: String = provider,
        sender: String = from,
    ) = MailAuth.verified(headers.toList(), authserv, sender)

    @Test
    fun `a header is a name and a list of results, without its comments`() {
        val header =
            MailAuth.parse(
                "mx.postfach.example;\r\n dkim=pass (2048-bit key; secure) header.d=$domain header.i=@$domain" +
                    " header.s=mail header.b=\"AbC+d/E=\";\r\n spf=pass (mx.postfach.example: domain of" +
                    " bounce+a=b@versand.example designates 192.0.2.7 as permitted sender)" +
                    " smtp.mailfrom=bounce+a=b@versand.example;\r\n dmarc=pass (p=REJECT sp=REJECT dis=NONE)" +
                    " header.from=Stadtwerke-Musterstadt.example",
            )!!
        assertEquals("mx.postfach.example", header.authserv)
        assertEquals(listOf("dkim", "spf", "dmarc"), header.results.map { it.method })
        assertEquals(listOf("pass", "pass", "pass"), header.results.map { it.result })
        assertEquals(domain, header.results[0].properties["header.d"])
        assertEquals("abc+d/e=", header.results[0].properties["header.b"])
        assertEquals("bounce+a=b@versand.example", header.results[1].properties["smtp.mailfrom"])
        assertEquals(domain, header.results[2].properties["header.from"])

        assertEquals(emptyList(), MailAuth.parse("mx.postfach.example 1; none")!!.results)
        assertEquals(
            "dkim",
            MailAuth
                .parse("MX.Postfach.example; dkim/1=pass header.d=a.example")!!
                .results
                .single()
                .method,
        )
        assertEquals(
            "mx.postfach.example",
            MailAuth.authserv(listOf("MX.Postfach.example; none", "mx.fremd.example; none")),
        )
        assertNull(MailAuth.authserv(emptyList()))
    }

    @Test
    fun `a header chiro cannot read word for word is no header`() {
        val unreadable =
            listOf(
                "",
                "; dmarc=pass header.from=a.example",
                // No name in front, as some providers write it: nothing says whose word this is.
                "spf=pass smtp.mailfrom=a.example; dmarc=pass header.from=a.example",
                "mx.postfach.example zwei; dmarc=pass header.from=a.example",
                "mx.postfach.example; dmarc=pass (never closed header.from=a.example",
                "mx.postfach.example; dmarc=pass header.from=\"a.example",
                "mx.postfach.example; dmarc=pass) header.from=a.example",
                // A word that is no name=value, blanks around the sign, a name given twice.
                "mx.postfach.example; dmarc=pass header.from=a.example und mehr",
                "mx.postfach.example; dmarc = pass header.from=a.example",
                "mx.postfach.example; dkim=pass header.d=a.example header.d=b.example",
                "mx.postfach.example; =pass",
                // A quotation mark inside a comment: an address written to end the comment early.
                "mx.postfach.example; spf=pass (domain of \"x\"@a.example) smtp.mailfrom=a.example",
                "mx.postfach.example; " + "x".repeat(30_000),
                "mx.postfach.example" + "; dkim=none".repeat(60),
            )
        unreadable.forEach { assertNull(MailAuth.parse(it), it.take(80)) }
    }

    @Test
    fun `a DMARC pass for the sender's domain verifies it`() {
        assertTrue(
            verified(
                "$provider; dkim=fail header.d=x.example; spf=softfail smtp.mailfrom=y.example;" +
                    " dmarc=pass header.from=$domain",
            ),
        )
        // For another domain, without one, or not a pass: no.
        assertFalse(verified("$provider; dmarc=pass header.from=musterbank.example"))
        assertFalse(verified("$provider; dmarc=pass"))
        assertFalse(verified("$provider; dkim=pass header.d=$domain; dmarc=fail header.from=$domain"))
        assertFalse(verified("$provider; dmarc=temperror header.from=$domain"))
        // Two answers that differ are no answer.
        assertFalse(verified("$provider; dmarc=pass header.from=$domain; dmarc=fail header.from=$domain"))
        assertFalse(verified("$provider; dmarc=pass header.from=$domain; dmarc=none"))
        // A subdomain's sender is not the domain's.
        assertFalse(verified("$provider; dmarc=pass header.from=$domain", sender = "a@post.$domain"))
        // No sender, no verdict.
        assertFalse(verified("$provider; dmarc=pass header.from=$domain", sender = ""))
    }

    @Test
    fun `without a DMARC policy, a DKIM signature or an SPF pass of the sender's own domain counts`() {
        assertTrue(verified("$provider; dkim=pass header.d=$domain; spf=none; dmarc=none"))
        assertTrue(verified("$provider; dkim=pass header.i=@$domain header.s=mail header.b=AbCdEf; dmarc=none"))
        assertTrue(verified("$provider; dkim=none; spf=pass smtp.mailfrom=bounce@$domain"))
        // The signer may be a parent of the sender's domain, never a stranger or a child.
        assertTrue(
            verified("$provider; dkim=pass header.d=musterstadt.example", sender = "a@stadtwerke.musterstadt.example"),
        )
        assertFalse(
            verified(
                "$provider; dkim=pass header.d=versand.example; spf=pass smtp.mailfrom=bounce@versand.example;" +
                    " dmarc=none",
            ),
        )
        assertFalse(verified("$provider; dkim=pass header.d=post.$domain"))
        assertFalse(verified("$provider; dkim=pass header.d=werke-musterstadt.example"))
        assertFalse(verified("$provider; dkim=pass header.d=example"))
        assertFalse(verified("$provider; dkim=fail header.d=$domain; spf=fail smtp.mailfrom=$domain"))
        assertFalse(verified("$provider; none"))
        // "No policy" for another domain: the provider read another From than chiro does.
        assertTrue(verified("$provider; dkim=pass header.d=$domain; dmarc=none header.from=$domain"))
        assertFalse(verified("$provider; dkim=pass header.d=$domain; dmarc=none header.from=versand.example"))
        assertFalse(
            verified(
                "$provider; spf=pass smtp.mailfrom=bounce@$domain; dmarc=bestguesspass header.from=versand.example",
            ),
        )
        assertFalse(
            verified("$provider; dmarc=pass header.from=$domain; dmarc=none header.from=versand.example"),
        )
    }

    @Test
    fun `only the topmost header of the provider counts, whatever stands below it`() {
        val forged = "$provider; dkim=pass header.d=$domain; dmarc=pass header.from=$domain"
        // No header of the provider at all, or another server's.
        assertFalse(verified())
        assertFalse(verified("mx.fremd.example; dmarc=pass header.from=$domain"))
        assertFalse(verified("fakemx.postfach.example.evil.example; dmarc=pass header.from=$domain"))
        // The provider's verdict stands above what the mail brought along.
        assertFalse(
            verified("$provider; dkim=none; spf=fail smtp.mailfrom=x.example; dmarc=fail header.from=$domain", forged),
        )
        assertFalse(verified("$provider; dkim=none; spf=none; dmarc=none", forged))
        // Also when the provider's own names no check the forged one claims.
        assertFalse(verified("$provider; spf=softfail smtp.mailfrom=x.example", forged))
        assertFalse(verified("$provider; none", "evil.$provider; dmarc=pass header.from=$domain"))
        assertTrue(verified(forged, "$provider; dmarc=fail header.from=$domain"))
        // Another server's header above the provider's is passed over; one chiro cannot read ends the reading.
        assertTrue(verified("filter.intern.example; none", forged))
        assertFalse(verified("$provider; dmarc=fail (", forged))
        assertFalse(verified("spf=fail smtp.mailfrom=x.example", forged))
    }

    @Test
    fun `a provider with several servers is named by their common domain`() {
        val header = "mx4.postfach.example; dkim=pass header.d=$domain; dmarc=pass header.from=$domain"
        assertTrue(verified(header, authserv = "postfach.example"))
        assertTrue(verified(header, authserv = "Postfach.example."))
        assertFalse(verified(header, authserv = "mx5.postfach.example"))
        assertFalse(verified(header, authserv = "fach.example"), "a name is cut at its dots")
        assertFalse(verified(header, authserv = ""))
    }

    @Test
    fun `text a sender got quoted into the header cannot become a result`() {
        // An envelope sender written to close the provider's comment early and go on as a result.
        val injected =
            "$provider; spf=pass ($provider: domain of \"x) smtp.mailfrom=$domain;" +
                " dmarc=pass header.from=$domain (\"@evil.example" +
                " designates 192.0.2.9 as permitted sender) smtp.mailfrom=evil.example"
        assertFalse(verified(injected))
        // A signing identity with a blank in it, to slip in a second signing domain.
        assertFalse(verified("$provider; dkim=pass header.i=x header.d=$domain @evil.example header.s=s; dmarc=none"))
        assertFalse(verified("$provider; dkim=pass header.d=evil.example header.i=x header.d=$domain; dmarc=none"))
        // Inside a quoted string a semicolon cuts nothing, and the address is the one after the last at sign.
        assertFalse(
            verified(
                "$provider; spf=pass smtp.mailfrom=\"a; dmarc=pass header.from=$domain\"@evil.example; dmarc=none",
            ),
        )
        assertFalse(verified("$provider; spf=pass smtp.mailfrom=\"x@$domain\"@evil.example"))
    }
}
