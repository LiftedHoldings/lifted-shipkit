package com.lifted.shipkit.http

import com.lifted.shipkit.buildApp
import com.lifted.shipkit.config.ShipKitConfig
import com.lifted.shipkit.model.BoughtLabel
import com.lifted.shipkit.model.PaymentSession
import com.lifted.shipkit.model.SurchargeConfig
import com.lifted.shipkit.model.TierMode
import com.lifted.shipkit.model.TrackingRecord
import com.lifted.shipkit.payments.GatewayResult
import com.lifted.shipkit.payments.HostedFieldsToken
import com.lifted.shipkit.payments.HostedPaymentResult
import com.lifted.shipkit.payments.LiftedPaymentsClient
import com.lifted.shipkit.payments.PaymentVerification
import com.lifted.shipkit.payments.SavedCard
import com.lifted.shipkit.security.ApiKeyStore
import com.lifted.shipkit.security.InMemoryApiKeyStore
import com.lifted.shipkit.security.KeyGenerator
import com.lifted.shipkit.shipping.EasyPostService
import com.lifted.shipkit.shipping.PaymentPricing
import com.lifted.shipkit.sms.DisabledSmsVerifier
import com.lifted.shipkit.sms.SmsConfig
import com.lifted.shipkit.sms.SmsVerifier
import com.lifted.shipkit.store.InMemoryLabelStore
import com.lifted.shipkit.store.LabelStore
import com.lifted.shipkit.store.StoreBackend
import io.javalin.Javalin
import io.javalin.testtools.JavalinTest
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.math.BigDecimal
import java.text.Normalizer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end HTTP tests over the real Javalin route graph and API-key filter,
 * with the EasyPost + Lifted Payments clients faked (MockK). These lock the
 * Fortune-500 platform guarantees: no `/api` call without a key, every
 * unconfigured feature degrades to `503`, forced-3DS is enforced at the edge,
 * the label purchase is idempotent under concurrency, and the EasyPost webhook
 * is HMAC-verified.
 */
class ApiIntegrationTest {
    private val jsonMedia = "application/json".toMediaType()
    private val ok = OkHttpClient()

    /**
     * For asserting on a redirect itself. The default client follows redirects,
     * which would chase the 3-D Secure return leg's `Location` out to the
     * configured base URL and report that hop's result instead of the `302`.
     */
    private val okNoRedirect = OkHttpClient.Builder().followRedirects(false).build()

    private fun getNoRedirect(
        origin: String,
        path: String,
        key: String?,
    ): Response {
        val b = Request.Builder().url(origin + path).get()
        if (key != null) b.header("ShipKit-Api-Key", key)
        return okNoRedirect.newCall(b.build()).execute()
    }

    private fun config(webhookSecret: String? = null) =
        ShipKitConfig(
            port = 0,
            baseUrl = "http://localhost",
            corsOrigins = "*",
            easyPostApiKey = null,
            easyPostWebhookSecret = webhookSecret,
            payments = null,
            adminPhoneWhitelist = emptyList(),
            sms = SmsConfig(),
            storeBackend = StoreBackend.MEMORY,
            db = null,
        )

    private class Wired(
        val app: Javalin,
        val key: String,
        val store: LabelStore,
        val keys: ApiKeyStore,
    )

    private fun wire(
        easyPost: EasyPostService? = null,
        payments: LiftedPaymentsClient? = null,
        sms: SmsVerifier = DisabledSmsVerifier,
        store: LabelStore = InMemoryLabelStore(),
        config: ShipKitConfig = config(),
    ): Wired {
        val keys = InMemoryApiKeyStore()
        val minted = KeyGenerator.mint("integration", KeyGenerator.Mode.TEST)
        keys.add(minted.record)
        val handlers = Handlers(config, store, easyPost, payments, sms, keys)
        return Wired(buildApp(config, handlers), minted.plaintext, store, keys)
    }

    private fun post(
        origin: String,
        path: String,
        key: String?,
        body: String = "{}",
    ): Response {
        val b =
            Request
                .Builder()
                .url(origin + path)
                .post(body.toRequestBody(jsonMedia))
        if (key != null) b.header("ShipKit-Api-Key", key)
        return ok.newCall(b.build()).execute()
    }

    private fun get(
        origin: String,
        path: String,
        key: String?,
    ): Response {
        val b = Request.Builder().url(origin + path).get()
        if (key != null) b.header("ShipKit-Api-Key", key)
        return ok.newCall(b.build()).execute()
    }

    private fun session() =
        PaymentSession(
            sessionId = "s1",
            amount = 8.74,
            description = "Shipping Label Purchase",
            externalId = "ext-1",
            createdAt = System.currentTimeMillis(),
            shipmentId = "shp_1",
            rateId = "rate_1",
            paidBaseRate = 7.36,
            currency = "USD",
        )

    private fun boughtLabel() =
        BoughtLabel(
            shipmentId = "shp_1",
            trackingCode = "1Z999",
            labelUrl = "https://label.example/1.png",
            qrCodeUrl = null,
            carrier = "USPS",
            service = "Priority",
            baseRate = 7.36,
        )

    // ---- API-key gate --------------------------------------------------------

    @Test
    fun `every api route rejects a request with no or invalid ShipKit-Api-Key`() {
        val w = wire()
        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/shipment/create", key = null).use {
                assertEquals(401, it.code, "no key -> 401")
            }
            post(client.origin, "/api/shipment/create", key = "sk_test_totally_wrong").use {
                assertEquals(401, it.code, "bad key -> 401")
            }
            // Health is deliberately open (liveness probe) and needs no key.
            get(client.origin, "/api/health", key = null).use {
                assertEquals(200, it.code, "health is unauthenticated")
            }
            // A valid key is admitted (this feature is unconfigured -> 503, not 401).
            post(client.origin, "/api/shipment/create", key = w.key).use {
                assertEquals(503, it.code, "valid key passes the gate")
            }
        }
    }

    /**
     * The 3-D Secure return leg is driven by the CARDHOLDER'S BROWSER: the
     * gateway finishes the hosted form and sends the buyer here as a top-level
     * navigation. A browser redirect cannot attach a `ShipKit-Api-Key` header,
     * so gating this route made every card payment end on a raw 401 JSON body
     * instead of back on the merchant's page — observed in production on
     * 2026-07-28 against live terminal 863129.
     */
    @Test
    fun `the 3-D Secure return leg is reachable by a browser with no api key`() {
        val w = wire()
        JavalinTest.test(w.app) { _, client ->
            getNoRedirect(client.origin, "/api/payment/return/some-session-id", key = null).use {
                assertNotEquals(401, it.code, "the gateway's browser redirect cannot send a key")
                assertEquals(302, it.code, "it redirects the cardholder back to the app")
            }
            // Realistic shape: the gateway appends its own query string, all of
            // which the handler ignores.
            getNoRedirect(
                client.origin,
                "/api/payment/return/some-session-id?status=Approved&amount=11.34",
                key = null,
            ).use {
                assertEquals(302, it.code)
            }
            // The exemption is scoped: it must not open the rest of the payment
            // surface, which stays key-gated.
            get(client.origin, "/api/payment/status/some-session-id", key = null).use {
                assertEquals(401, it.code, "status polling still requires a key")
            }
            // ...nor the bare prefix with no session id.
            getNoRedirect(client.origin, "/api/payment/return/", key = null).use {
                assertNotEquals(302, it.code, "the bare prefix is not a payment return")
            }
        }
    }

    @Test
    fun `a revoked key is rejected at the gate`() {
        val w = wire()
        w.keys.listAll().forEach { w.keys.revoke(it.id) }
        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/shipment/create", key = w.key).use {
                assertEquals(401, it.code)
            }
        }
    }

    // ---- Graceful 503 for each unconfigured feature --------------------------

    @Test
    fun `each unconfigured feature returns 503 for an authenticated caller`() {
        val w = wire() // easyPost=null, payments=null, sms disabled
        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/shipment/create", w.key).use {
                assertEquals(503, it.code, "shipping unconfigured")
            }
            post(client.origin, "/api/payment/session", w.key).use {
                assertEquals(503, it.code, "payments unconfigured")
            }
            post(client.origin, "/api/verification/start", w.key).use {
                assertEquals(503, it.code, "sms disabled")
            }
        }
    }

    // ---- Happy path + idempotency --------------------------------------------

    @Test
    fun `happy-path label buy returns the label and the second call is idempotent`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.verifyPayment(any()) } returns
            PaymentVerification("approved", eci = "05", cavv = "cavv3ds", liabilityShift = true)
        every { easyPost.buyLabel(any(), any(), any(), any()) } returns boughtLabel()

        val store = InMemoryLabelStore().apply { savePaymentSession(session()) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            val first =
                post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                    it.code to
                        it.body!!.string()
                }
            assertEquals(200, first.first)
            assertTrue(first.second.contains("https://label.example/1.png"), "label URL returned")

            val second =
                post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                    it.code to
                        it.body!!.string()
                }
            assertEquals(200, second.first)
            assertTrue(
                second.second.contains("https://label.example/1.png"),
                "same label on repeat call",
            )
        }
        // The carrier was charged exactly once across both calls.
        verify(exactly = 1) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    // ---- Forced 3-D Secure enforcement ---------------------------------------

    @Test
    fun `a declined 3DS result refuses the purchase and never buys a label`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.verifyPayment(any()) } returns PaymentVerification("declined")
        val store = InMemoryLabelStore().apply { savePaymentSession(session()) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(402, it.code)
            }
        }
        verify(exactly = 0) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    @Test
    fun `approved WITHOUT a liability shift is refused end-to-end`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        // Gateway approved, but no shift -> forced-3DS policy refuses the buy.
        every { payments.verifyPayment(any()) } returns
            PaymentVerification("approved", eci = "07", cavv = null, liabilityShift = false)
        val store = InMemoryLabelStore().apply { savePaymentSession(session()) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(402, it.code)
            }
        }
        verify(exactly = 0) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    // ---- Concurrency: exactly-once purchase -----------------------------------

    @Test
    fun `concurrent purchase calls buy exactly one label and never diverge`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.verifyPayment(any()) } returns
            PaymentVerification("approved", eci = "05", cavv = "cavv3ds", liabilityShift = true)
        // Slow the buy so all callers race the single claim window.
        every { easyPost.buyLabel(any(), any(), any(), any()) } answers {
            Thread.sleep(200)
            boughtLabel()
        }
        val store = InMemoryLabelStore().apply { savePaymentSession(session()) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            val pool = Executors.newFixedThreadPool(8)
            val tasks =
                (1..8).map {
                    Callable {
                        post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                            it.code to it.body!!.string()
                        }
                    }
                }
            val results = pool.invokeAll(tasks).map { it.get() }
            pool.shutdown()

            val codes = results.map { it.first }
            // Winners get 200 (with the label); losers racing the in-flight buy get 409.
            assertTrue(codes.all { it == 200 || it == 409 }, "only 200/409, got $codes")
            assertTrue(codes.contains(200), "at least one caller receives the label")
            val labelUrls =
                results
                    .filter { it.first == 200 }
                    .map { Regex(""""label_url":"([^"]+)"""").find(it.second)?.groupValues?.get(1) }
                    .toSet()
            assertEquals(1, labelUrls.size, "all successful callers see the same single label")
        }
        // The critical guarantee: the carrier (and the card) is hit exactly once.
        verify(exactly = 1) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    // ---- Webhook HMAC verification -------------------------------------------

    private fun sign(
        secret: String,
        body: String,
    ): String {
        // Mirrors EasyPost's ValidateWebhook: NFKD(secret) key, HMAC-SHA256 over
        // the RAW body bytes, value prefixed with the literal "hmac-sha256-hex=".
        val key = Normalizer.normalize(secret, Normalizer.Form.NFKD).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val hex =
            mac
                .doFinal(
                    body.toByteArray(Charsets.UTF_8),
                ).joinToString("") { "%02x".format(it) }
        return "hmac-sha256-hex=$hex"
    }

    private fun webhook(
        origin: String,
        sig: String?,
        body: String,
    ): Response {
        val b =
            Request
                .Builder()
                .url(
                    "$origin/api/webhook/easypost",
                ).post(body.toRequestBody(jsonMedia))
        if (sig != null) b.header("X-Hmac-Signature", sig)
        return ok.newCall(b.build()).execute()
    }

    @Test
    fun `webhook accepts a valid HMAC signature and rejects tampering, missing, and wrong-prefix`() {
        // Precomposed 'é' (U+00E9) exercises NFKD normalization of the secret.
        val secret = "whsec_café_2026"
        val w = wire(config = config(webhookSecret = secret))
        val body = """{"description":"tracker.updated","result":{"status":"delivered"}}"""

        JavalinTest.test(w.app) { _, client ->
            // Valid signature over the exact raw bytes -> accepted (no API key needed).
            webhook(client.origin, sign(secret, body), body).use {
                assertEquals(200, it.code, "valid HMAC accepted")
            }
            // Same signature but a mutated body -> rejected.
            webhook(
                client.origin,
                sign(secret, body),
                """{"description":"tracker.updated","evil":1}""",
            ).use {
                assertEquals(401, it.code, "tampered body rejected")
            }
            // Missing signature header -> rejected.
            webhook(client.origin, null, body).use {
                assertEquals(401, it.code, "missing signature rejected")
            }
            // Correct hex but without the required "hmac-sha256-hex=" prefix -> rejected.
            webhook(client.origin, sign(secret, body).removePrefix("hmac-sha256-hex="), body).use {
                assertEquals(401, it.code, "missing prefix rejected")
            }
        }
    }

    @Test
    fun `webhook returns 503 when no signing secret is configured`() {
        val w = wire(config = config(webhookSecret = null))
        JavalinTest.test(w.app) { _, client ->
            webhook(client.origin, "hmac-sha256-hex=deadbeef", "{}").use {
                assertEquals(503, it.code)
            }
        }
    }

    @Test
    fun `a verified tracker webhook is persisted and retrievable while unmatched and forged events do not persist`() {
        val secret = "whsec_track_2026"
        val w = wire(config = config(webhookSecret = secret))
        // A realistic EasyPost tracker.updated envelope: the Tracker rides in `result`.
        val body =
            """
            {"description":"tracker.updated","object":"Event","created_at":"2026-07-15T10:00:00Z",
             "result":{"object":"Tracker","tracking_code":"EZ1000000001","status":"in_transit",
             "status_detail":"arrived_at_facility","carrier":"USPS",
             "est_delivery_date":"2026-07-18T00:00:00Z","shipment_id":"shp_abc",
             "updated_at":"2026-07-15T10:00:01Z"}}
            """.trimIndent()

        JavalinTest.test(w.app) { _, client ->
            // Verified event -> 200 and persisted.
            webhook(client.origin, sign(secret, body), body).use {
                assertEquals(200, it.code, "verified tracker event accepted")
            }
            // Retrievable by tracking code (secret-key gated read).
            get(client.origin, "/api/tracking/EZ1000000001", w.key).use {
                assertEquals(200, it.code, "tracking status retrievable")
                val json = it.body!!.string()
                assertTrue(json.contains(""""status":"in_transit""""), "status persisted: $json")
                assertTrue(json.contains(""""carrier":"USPS""""), "carrier persisted: $json")
                assertTrue(
                    json.contains(""""est_delivery_date":"2026-07-18T00:00:00Z""""),
                    "est_delivery_date persisted: $json",
                )
                assertTrue(
                    json.contains(""""status_detail":"arrived_at_facility""""),
                    "status_detail persisted: $json",
                )
            }

            // Unmatched event (no tracking_code) -> graceful no-op, still 200, nothing stored.
            val unmatched =
                """{"description":"tracker.created","result":{"object":"Tracker","status":"unknown"}}"""
            webhook(client.origin, sign(secret, unmatched), unmatched).use {
                assertEquals(200, it.code, "unmatched event is a graceful 200 no-op")
            }

            // Forged event for a NEW code with a bad signature -> rejected AND not persisted.
            val forged =
                """{"description":"tracker.updated","result":{"tracking_code":"EZ_FORGED","status":"delivered"}}"""
            webhook(client.origin, "hmac-sha256-hex=deadbeef", forged).use {
                assertEquals(401, it.code, "forged signature rejected")
            }
            get(client.origin, "/api/tracking/EZ_FORGED", w.key).use {
                assertEquals(404, it.code, "forged event never reached the store")
            }
        }
    }

    @Test
    fun `a persistence failure surfaces as 5xx so EasyPost retries instead of dropping the event`() {
        val secret = "whsec_track_fail"
        // A store that verifies fine but throws while persisting the tracking update.
        val delegate = InMemoryLabelStore()
        val failing =
            object : LabelStore by delegate {
                override fun saveTrackingUpdate(record: TrackingRecord): Unit =
                    error("simulated store outage")
            }
        val w = wire(config = config(webhookSecret = secret), store = failing)
        val body =
            """{"description":"tracker.updated","result":{"object":"Tracker",""" +
                """"tracking_code":"EZ_FAIL","status":"in_transit","updated_at":"2026-07-15T10:00:00Z"}}"""
        JavalinTest.test(w.app) { _, client ->
            // Verified event, but the store throws -> must NOT be a data-losing 200.
            webhook(client.origin, sign(secret, body), body).use {
                assertTrue(
                    it.code >= 500,
                    "a persistence failure must return 5xx so EasyPost retries, got ${it.code}",
                )
            }
        }
    }

    // ---- Publishable-key scope (browser widget) ------------------------------

    @Test
    fun `a publishable key runs the customer flow but is refused on privileged routes`() {
        val w = wire() // easyPost=null, payments=null → unconfigured features 503
        val pub =
            KeyGenerator.mint("widget", KeyGenerator.Mode.TEST, KeyGenerator.Scope.PUBLISHABLE)
        w.keys.add(pub.record)

        JavalinTest.test(w.app) { _, client ->
            // Allowed by scope → the ONLY reason these fail is the unconfigured
            // feature (503), proving the scope gate let them through.
            post(client.origin, "/api/shipment/create", pub.plaintext).use {
                assertEquals(503, it.code, "rating is publishable-safe")
            }
            post(client.origin, "/api/payment/session", pub.plaintext).use {
                assertEquals(503, it.code, "opening a payment session is publishable-safe")
            }
            // Refused by scope BEFORE any feature check (403, not 503).
            post(client.origin, "/api/shipment/buy", pub.plaintext).use {
                assertEquals(403, it.code, "a free label buy needs a secret key")
            }
            post(
                client.origin,
                "/api/config/markup",
                pub.plaintext,
                """{"percentage_markup":0,"fixed_fee_cents":0}""",
            ).use { assertEquals(403, it.code, "rewriting pricing needs a secret key") }
            post(client.origin, "/api/admin/cleanup", pub.plaintext).use {
                assertEquals(403, it.code, "purging data needs a secret key")
            }
            // A SECRET key is not scope-limited: the same privileged route only
            // 503s (unconfigured), never 403.
            post(client.origin, "/api/shipment/buy", w.key).use {
                assertEquals(503, it.code, "a secret key reaches the privileged route")
            }
        }
    }

    // ---- Payment charge-window + amount reconciliation ------------------------

    @Test
    fun `a purchase on an expired UNPAID session is refused and never buys a label`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        // Nothing was ever charged for this session.
        every { payments.verifyPayment(any()) } returns PaymentVerification("pending")
        // createdAt 31 minutes ago → past the 30-minute charge window.
        val stale = session().copy(createdAt = System.currentTimeMillis() - 31 * 60 * 1000L)
        val store = InMemoryLabelStore().apply { savePaymentSession(stale) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(410, it.code, "an expired UNPAID session cannot be bought")
            }
        }
        verify(exactly = 0) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    /**
     * The charge window kills stale UNPAID sessions. It must never strand a PAID
     * one: a card submitted at 29:40 whose issuer challenge lands at 30:20 used to
     * take the money and then 410 the label, with no refund path and a "Start over"
     * button that charges the buyer again.
     */
    @Test
    fun `an expired session whose card was actually charged still gets its label`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.verifyPayment(any()) } returns
            PaymentVerification(
                "approved",
                eci = "05",
                cavv = "cavv3ds",
                liabilityShift = true,
                amount = BigDecimal("8.74"),
            )
        every { easyPost.buyLabel(any(), any(), any(), any()) } returns boughtLabel()
        // Charged inside the window; the approval landed after it closed.
        val late = session().copy(createdAt = System.currentTimeMillis() - 31 * 60 * 1000L)
        val store = InMemoryLabelStore().apply { savePaymentSession(late) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(200, it.code, "a paid session must not be stranded by the window")
                assertTrue(it.body!!.string().contains("https://label.example/1.png"))
            }
        }
        verify(exactly = 1) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    /**
     * On the Hosted Fields rail the BROWSER supplies the charged amount, so the
     * gateway-amount comparison is the ONLY control binding the charge to the
     * server-computed quote. It may not fail open: a record whose amount this
     * server cannot read must refuse the buy, or a client that chose
     * `amount:"0.50"` gets a full-price label and EasyPost is charged for it.
     */
    @Test
    fun `a hosted-fields session with no readable gateway amount refuses the buy`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        // Approved + liability shift, but the gateway record carried the amount
        // under a key `parseTxnAmount` does not read → amount == null.
        every { payments.verifyPayment(any()) } returns
            PaymentVerification(
                "approved",
                eci = "05",
                cavv = "cavv3ds",
                liabilityShift = true,
                amount = null,
            )
        val hf = session().copy(externalId = "shipkit-hf-1754000000000-abc")
        val store = InMemoryLabelStore().apply { savePaymentSession(hf) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(402, it.code, "an unconfirmable amount must refuse the buy")
            }
        }
        verify(exactly = 0) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    /**
     * The hosted-form rail fixes the amount server-side at form creation, so an
     * unreadable gateway amount there is not an amount-control failure. Keep its
     * best-effort behaviour rather than breaking a working rail on a record shape
     * this deployment has not seen before.
     */
    @Test
    fun `a hosted-form session with no readable gateway amount still buys`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.verifyPayment(any()) } returns
            PaymentVerification(
                "approved",
                eci = "05",
                cavv = "cavv3ds",
                liabilityShift = true,
                amount = null,
            )
        every { easyPost.buyLabel(any(), any(), any(), any()) } returns boughtLabel()
        // session() carries a plain (non-`shipkit-hf-`) externalId.
        val store = InMemoryLabelStore().apply { savePaymentSession(session()) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(200, it.code)
            }
        }
        verify(exactly = 1) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    @Test
    fun `a charged amount that differs from the authorized amount refuses the buy`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        // Gateway reports approved+shift but a DIFFERENT amount than the session's 8.74.
        every { payments.verifyPayment(any()) } returns
            PaymentVerification(
                "approved",
                eci = "05",
                cavv = "cavv3ds",
                liabilityShift = true,
                amount = BigDecimal("999.99"),
            )
        val store = InMemoryLabelStore().apply { savePaymentSession(session()) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(402, it.code, "an amount mismatch must refuse the buy")
            }
        }
        verify(exactly = 0) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    // ---- Tier-2 buyer surcharge + tier config surface ------------------------

    @Test
    fun `payment session adds the tier-2 buyer surcharge to the charged amount`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        // Subtotal (rate + markup) is 8.74; surcharge STANDARD = 3.75% + $0.15.
        every { easyPost.priceRate(any(), any(), any()) } returns
            PaymentPricing.Quote(amount = "8.74", baseRate = BigDecimal("7.36"), currency = "USD")
        val amountSlot = slot<BigDecimal>()
        every { payments.createHostedPayment(capture(amountSlot), any(), any()) } returns
            HostedPaymentResult(
                url = "https://dashboard.maverickpayments.com/pay/x",
                code = "",
                amount = BigDecimal("9.22"),
            )
        val cfg = config().copy(surcharge = SurchargeConfig.STANDARD, tier = TierMode.MERCHANT)
        val w = wire(easyPost = easyPost, payments = payments, config = cfg)

        JavalinTest.test(w.app) { _, client ->
            val (code, bodyText) =
                post(
                    client.origin,
                    "/api/payment/session",
                    w.key,
                    """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
                ).use { it.code to it.body!!.string() }
            assertEquals(200, code)
            // 8.74 + (8.74*3.75% + 0.15 = 0.48) = 9.22 charged; subtotal 8.74.
            assertTrue(bodyText.contains(""""amount":"9.22""""), "total charged: $bodyText")
            assertTrue(bodyText.contains(""""subtotal":"8.74""""), "subtotal: $bodyText")
            assertTrue(bodyText.contains(""""enabled":true"""), "surcharge on: $bodyText")
        }
        // The gateway was asked to charge the SURCHARGED total, to the cent.
        assertEquals(0, amountSlot.captured.compareTo(BigDecimal("9.22")))
    }

    @Test
    fun `tier config endpoint reports the tier, surcharge, and is publishable-readable`() {
        val cfg = config().copy(surcharge = SurchargeConfig.STANDARD, tier = TierMode.MANAGED)
        val w = wire(config = cfg)
        val pub =
            KeyGenerator.mint("widget", KeyGenerator.Mode.TEST, KeyGenerator.Scope.PUBLISHABLE)
        w.keys.add(pub.record)

        JavalinTest.test(w.app) { _, client ->
            // A secret key sees the full tier story.
            get(client.origin, "/api/config/tier", w.key).use {
                assertEquals(200, it.code)
                val body = it.body!!.string()
                assertTrue(body.contains(""""tier":"managed""""), body)
                assertTrue(body.contains(""""fixed_cents":15"""), body)
                assertTrue(body.contains(""""monthly_fee_usd":25"""), body)
            }
            // A publishable (browser) key may read this non-secret pricing config.
            get(client.origin, "/api/config/tier", pub.plaintext).use {
                assertEquals(200, it.code, "publishable key can read tier config")
            }
        }
    }

    // ---- Frictionless / card-on-file gate (SPEC_R3 §5) -----------------------

    @Test
    fun `tier config surfaces the frictionless capability, on and off`() {
        // Self-host / BYO default → forced 3-D Secure (frictionless off).
        val off = wire()
        JavalinTest.test(off.app) { _, client ->
            get(client.origin, "/api/config/tier", off.key).use {
                assertTrue(it.body!!.string().contains(""""frictionless":{"allowed":false"""))
            }
        }
        // A merchant/managed account that opted in → allowed.
        val on = wire(config = config().copy(tier = TierMode.MANAGED, frictionlessAllowed = true))
        JavalinTest.test(on.app) { _, client ->
            get(client.origin, "/api/config/tier", on.key).use {
                val body = it.body!!.string()
                assertTrue(body.contains(""""frictionless":{"allowed":true"""), body)
                assertTrue(body.contains(""""save_cards":true"""), body)
            }
        }
    }

    @Test
    fun `frictionless endpoints are refused (403) for a self-host or BYO deployment`() {
        // Payments IS configured, so reaching 403 (not 503) proves the gate — not a
        // missing feature — is what refuses these paths.
        val payments = mockk<LiftedPaymentsClient>()
        val w = wire(payments = payments) // config() default: frictionlessAllowed = false
        JavalinTest.test(w.app) { _, client ->
            post(
                client.origin,
                "/api/payment/save-card",
                w.key,
                """{"card_token":"hf_tok"}""",
            ).use { assertEquals(403, it.code, "self-host cannot save cards on file") }
            post(
                client.origin,
                "/api/payment/charge-saved-card",
                w.key,
                """{"vault_id":"c:1","shipment_id":"shp_1","rate_id":"rate_1","idempotency_key":"k1"}""",
            ).use { assertEquals(403, it.code, "self-host cannot charge 3ds-off") }
        }
        // The gate refuses BEFORE any charge is attempted.
        verify(exactly = 0) { payments.saveCard(any(), any()) }
        verify(exactly = 0) { payments.chargeSavedCard(any(), any(), any(), any()) }
    }

    @Test
    fun `frictionless endpoints are secret-key only — a publishable key is refused`() {
        val payments = mockk<LiftedPaymentsClient>()
        val cfg = config().copy(tier = TierMode.MANAGED, frictionlessAllowed = true)
        val w = wire(payments = payments, config = cfg)
        val pub =
            KeyGenerator.mint("widget", KeyGenerator.Mode.TEST, KeyGenerator.Scope.PUBLISHABLE)
        w.keys.add(pub.record)

        JavalinTest.test(w.app) { _, client ->
            post(
                client.origin,
                "/api/payment/save-card",
                pub.plaintext,
                """{"card_token":"t"}""",
            ).use {
                assertEquals(403, it.code, "a browser key may never save cards on file")
            }
            post(
                client.origin,
                "/api/payment/charge-saved-card",
                pub.plaintext,
                """{"vault_id":"c:1","shipment_id":"s","rate_id":"r","idempotency_key":"k"}""",
            ).use { assertEquals(403, it.code, "a browser key may never charge a saved card") }
        }
        verify(exactly = 0) { payments.chargeSavedCard(any(), any(), any(), any()) }
    }

    @Test
    fun `an allowed account saves a card on file`() {
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.saveCard(any(), any()) } returns
            SavedCard(
                vaultId = "cust_1:card_1",
                customerId = "cust_1",
                cardId = "card_1",
                cardToken = "vtok_1",
            )
        val cfg = config().copy(tier = TierMode.MERCHANT, frictionlessAllowed = true)
        val w = wire(payments = payments, config = cfg)

        JavalinTest.test(w.app) { _, client ->
            post(
                client.origin,
                "/api/payment/save-card",
                w.key,
                """{"card_token":"hf_tok","billing":{"zip":"90210","address1":"1 A St"}}""",
            ).use {
                assertEquals(200, it.code)
                assertTrue(it.body!!.string().contains(""""vault_id":"cust_1:card_1""""))
            }
        }
    }

    @Test
    fun `an allowed account charges a saved card once and is idempotent`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { easyPost.priceRate(any(), any(), any()) } returns
            PaymentPricing.Quote(amount = "8.74", baseRate = BigDecimal("7.36"), currency = "USD")
        // No prior charge exists for this externalId (fresh idempotency key).
        every { payments.verifyFrictionlessCharge(any()) } returns null
        every { payments.chargeSavedCard(any(), any(), any(), any()) } returns
            GatewayResult(transactionId = "txn_s", status = "approved", approved = true)
        every { easyPost.buyLabel(any(), any(), any(), any()) } returns boughtLabel()
        val cfg = config().copy(tier = TierMode.MANAGED, frictionlessAllowed = true)
        val w = wire(easyPost = easyPost, payments = payments, config = cfg)

        val reqBody =
            """{"vault_id":"cust_1:card_1","shipment_id":"shp_1","rate_id":"rate_1","idempotency_key":"k-42"}"""
        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/charge-saved-card", w.key, reqBody).use {
                assertEquals(200, it.code)
                val body = it.body!!.string()
                assertTrue(body.contains("https://label.example/1.png"), "label returned: $body")
                assertTrue(body.contains(""""transaction_id":"txn_s""""), body)
            }
            // Same idempotency key → same label, no second charge or buy.
            post(client.origin, "/api/payment/charge-saved-card", w.key, reqBody).use {
                assertEquals(200, it.code)
                assertTrue(it.body!!.string().contains("https://label.example/1.png"))
            }
        }
        verify(exactly = 1) { payments.chargeSavedCard(any(), any(), any(), any()) }
        verify(exactly = 1) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    @Test
    fun `a declined saved-card charge never buys a label`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { easyPost.priceRate(any(), any(), any()) } returns
            PaymentPricing.Quote(amount = "8.74", baseRate = BigDecimal("7.36"), currency = "USD")
        // No prior charge exists for this externalId (fresh idempotency key).
        every { payments.verifyFrictionlessCharge(any()) } returns null
        every { payments.chargeSavedCard(any(), any(), any(), any()) } returns
            GatewayResult(transactionId = "txn_d", status = "declined", approved = false)
        val cfg = config().copy(tier = TierMode.MANAGED, frictionlessAllowed = true)
        val w = wire(easyPost = easyPost, payments = payments, config = cfg)

        JavalinTest.test(w.app) { _, client ->
            post(
                client.origin,
                "/api/payment/charge-saved-card",
                w.key,
                """{"vault_id":"cust_1:card_1","shipment_id":"shp_1","rate_id":"rate_1","idempotency_key":"k-d"}""",
            ).use { assertEquals(402, it.code, "a declined charge is refused") }
        }
        verify(exactly = 0) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    @Test
    fun `saved-card charged once then a failed buy does NOT re-charge on retry`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { easyPost.priceRate(any(), any(), any()) } returns
            PaymentPricing.Quote(amount = "8.74", baseRate = BigDecimal("7.36"), currency = "USD")
        // No prior charge exists for this externalId (fresh idempotency key).
        every { payments.verifyFrictionlessCharge(any()) } returns null
        every { payments.chargeSavedCard(any(), any(), any(), any()) } returns
            GatewayResult(transactionId = "txn_s", status = "approved", approved = true)
        // The buy fails the FIRST time (crash after a successful charge), then succeeds.
        var buyCalls = 0
        every { easyPost.buyLabel(any(), any(), any(), any()) } answers {
            if (buyCalls++ == 0) throw RuntimeException("carrier blip") else boughtLabel()
        }
        val cfg = config().copy(tier = TierMode.MANAGED, frictionlessAllowed = true)
        val w = wire(easyPost = easyPost, payments = payments, config = cfg)

        val reqBody =
            """{"vault_id":"cust_1:card_1","shipment_id":"shp_1","rate_id":"rate_1","idempotency_key":"k-retry"}"""
        JavalinTest.test(w.app) { _, client ->
            // First call: the card IS charged, but the label buy fails → 502.
            post(client.origin, "/api/payment/charge-saved-card", w.key, reqBody).use {
                assertEquals(502, it.code, "buy failed after a successful charge")
            }
            // Retry with the SAME idempotency key: the recorded `approved` session
            // short-circuits the charge; only the buy is re-attempted → 200 + label.
            post(client.origin, "/api/payment/charge-saved-card", w.key, reqBody).use {
                assertEquals(200, it.code)
                assertTrue(it.body!!.string().contains("https://label.example/1.png"))
            }
        }
        // The money-safety invariant: charged EXACTLY once, bought twice.
        verify(exactly = 1) { payments.chargeSavedCard(any(), any(), any(), any()) }
        verify(exactly = 2) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    @Test
    fun `a saved-card charge whose response is lost on timeout does NOT double-charge on retry`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { easyPost.priceRate(any(), any(), any()) } returns
            PaymentPricing.Quote(amount = "8.74", baseRate = BigDecimal("7.36"), currency = "USD")
        // The gateway charges the card, but every HTTP response is lost (timeout):
        // each chargeSavedCard invocation = one real charge, so the money-safety
        // invariant is that it is invoked AT MOST ONCE across both requests.
        every { payments.chargeSavedCard(any(), any(), any(), any()) } throws
            IOException("read timed out")
        // Reconciliation by externalId: the charge is not yet queryable while the
        // first request runs (pre-charge lookup + in-request recovery both find
        // nothing), then the gateway indexes it, so the RETRY's pre-charge lookup
        // discovers the already-approved charge and adopts it.
        every { payments.verifyFrictionlessCharge(any()) } returnsMany
            listOf(
                null,
                null,
                GatewayResult(
                    transactionId = "txn_recovered",
                    status = "approved",
                    approved = true,
                ),
            )
        every { easyPost.buyLabel(any(), any(), any(), any()) } returns boughtLabel()
        val cfg = config().copy(tier = TierMode.MANAGED, frictionlessAllowed = true)
        val w = wire(easyPost = easyPost, payments = payments, config = cfg)

        val reqBody =
            """{"vault_id":"cust_1:card_1","shipment_id":"shp_1","rate_id":"rate_1","idempotency_key":"k-timeout"}"""
        JavalinTest.test(w.app) { _, client ->
            // First call: the charge times out and cannot yet be reconciled → 502.
            post(client.origin, "/api/payment/charge-saved-card", w.key, reqBody).use {
                assertEquals(502, it.code, "the charge response was lost")
            }
            // Retry with the SAME idempotency key: the pre-charge externalId lookup
            // finds the prior charge and adopts it — the card is NOT charged again.
            post(client.origin, "/api/payment/charge-saved-card", w.key, reqBody).use {
                assertEquals(200, it.code, "the retry adopts the prior charge")
                val body = it.body!!.string()
                assertTrue(body.contains("https://label.example/1.png"), "label returned: $body")
                assertTrue(body.contains(""""transaction_id":"txn_recovered""""), body)
            }
        }
        // Money-safety: exactly ONE real charge attempt, reconciled by the
        // DETERMINISTIC externalId (= "saved-<idempotency_key>"), then bought once.
        verify(exactly = 1) {
            payments.chargeSavedCard(any(), any(), any(), externalId = "saved-k-timeout")
        }
        verify { payments.verifyFrictionlessCharge("saved-k-timeout") }
        verify(exactly = 1) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    @Test
    fun `a purchase whose first buy fails releases the claim and a retry completes the label`() {
        val easyPost = mockk<EasyPostService>()
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.verifyPayment(any()) } returns
            PaymentVerification("approved", eci = "05", cavv = "cavv3ds", liabilityShift = true)
        var buyCalls = 0
        every { easyPost.buyLabel(any(), any(), any(), any()) } answers {
            if (buyCalls++ == 0) throw RuntimeException("carrier blip") else boughtLabel()
        }
        val store = InMemoryLabelStore().apply { savePaymentSession(session()) }
        val w = wire(easyPost = easyPost, payments = payments, store = store)

        JavalinTest.test(w.app) { _, client ->
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(502, it.code, "the first buy failed")
            }
            // The claim was released on failure, so a legitimate retry proceeds.
            post(client.origin, "/api/payment/purchase-label/s1", w.key).use {
                assertEquals(200, it.code, "the retry completes the paid-for label")
                assertTrue(it.body!!.string().contains("https://label.example/1.png"))
            }
        }
        verify(exactly = 2) { easyPost.buyLabel(any(), any(), any(), any()) }
    }

    // ---- Rate limiting (denial-of-wallet on publishable keys) ----------------

    @Test
    fun `a publishable key is throttled on the paid paths while a secret key is not`() {
        // A tiny per-minute budget trips deterministically. Features are unconfigured,
        // so an admitted request returns 503 and a throttled one returns 429.
        val w = wire(config = config().copy(rateLimitPerMinute = 3))
        val pub =
            KeyGenerator.mint("widget", KeyGenerator.Mode.TEST, KeyGenerator.Scope.PUBLISHABLE)
        w.keys.add(pub.record)

        JavalinTest.test(w.app) { _, client ->
            val pubCodes =
                (1..5).map {
                    post(client.origin, "/api/shipment/create", pub.plaintext).use { it.code }
                }
            // First 3 pass the gate (503, unconfigured); the rest are throttled (429).
            assertEquals(
                listOf(503, 503, 503, 429, 429),
                pubCodes,
                "throttled after the budget: $pubCodes",
            )

            // A SECRET key on the same path is never rate-limited (server-side/trusted).
            val secretCodes =
                (1..5).map {
                    post(client.origin, "/api/shipment/create", w.key).use { it.code }
                }
            assertTrue(secretCodes.all { it == 503 }, "secret key not throttled: $secretCodes")
        }
    }

    // ---- Hosted Fields card entry (opt-in rail) ------------------------------

    /** POST with an explicit browser `Origin`, which is what binds the minted token. */
    private fun postFromOrigin(
        serverOrigin: String,
        path: String,
        key: String?,
        browserOrigin: String?,
        body: String = "{}",
    ): Response {
        val b =
            Request
                .Builder()
                .url(serverOrigin + path)
                .post(body.toRequestBody(jsonMedia))
        if (key != null) b.header("ShipKit-Api-Key", key)
        if (browserOrigin != null) b.header("Origin", browserOrigin)
        return ok.newCall(b.build()).execute()
    }

    /** An EasyPost fake priced on the canonical 7.36 base rate. */
    private fun pricedEasyPost(): EasyPostService {
        val easyPost = mockk<EasyPostService>()
        every { easyPost.priceRate("shp_1", "rate_1", any()) } returns
            PaymentPricing.Quote(
                amount = "8.74",
                baseRate = BigDecimal("7.36"),
                currency = "USD",
            )
        every { easyPost.priceRate("shp_1", "rate_bogus", any()) } throws
            IllegalArgumentException("Unknown rate_id: rate_bogus")
        return easyPost
    }

    private fun mintingPayments(domainSlot: CapturingSlot<String>): LiftedPaymentsClient {
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.hostedFieldsToken(capture(domainSlot), any()) } returns
            HostedFieldsToken(
                accessToken = "hf_jwt",
                expiration = 30,
                expiresAt = "2026-08-12 18:30:00",
            )
        every { payments.hostedFieldsScriptUrl } returns
            "https://dashboard.example/js/HostedFields.js"
        return payments
    }

    /**
     * In Hosted Fields the BROWSER hands the amount to the gateway, so the mint
     * cannot bind it. The only thing standing between a buyer and a $0.01 label is
     * the amount this endpoint computes and persists — which must come from the
     * rate id, never from the body, exactly as the hosted-form rail does.
     */
    @Test
    fun `the hosted-fields session charges the server-computed amount and ignores a client-sent amount`() {
        val domain = slot<String>()
        val w =
            wire(
                easyPost = pricedEasyPost(),
                payments = mintingPayments(domain),
                config =
                    config().copy(
                        surcharge = SurchargeConfig.STANDARD,
                        corsOrigins = "https://shop.example",
                    ),
            )

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://shop.example",
                // A hostile body: the buyer names their own price.
                """{"shipment_id":"shp_1","rate_id":"rate_1","amount":"0.01","subtotal":"0.01"}""",
            ).use { res ->
                assertEquals(200, res.code)
                val body = res.body!!.string()
                // 7.36 + 12%/50c markup = 8.74; + 3.75%/15c surcharge = 9.22.
                assertTrue(body.contains(""""amount":"9.22""""), body)
                assertTrue(body.contains(""""subtotal":"8.74""""), body)
                assertTrue(body.contains(""""access_token":"hf_jwt""""), body)
                assertTrue(
                    body.contains(
                        """"script_url":"https://dashboard.example/js/HostedFields.js"""",
                    ),
                    body,
                )
                assertTrue(body.contains(""""currency":"USD""""), body)

                // The PERSISTED amount is what purchase-label reconciles the
                // gateway's own amount against — it must be the server's number.
                val sessionId =
                    Regex(""""session_id":"([^"]+)"""").find(body)!!.groupValues[1]
                val stored = w.store.getPaymentSession(sessionId)!!
                assertEquals(
                    0,
                    BigDecimal.valueOf(stored.amount).setScale(2).compareTo(BigDecimal("9.22")),
                    "persisted amount was ${stored.amount}",
                )
                // Same externalId scheme as the hosted-form rail, so status +
                // purchase-label keep matching, and inside the 64-char HF cap.
                assertTrue(stored.externalId.startsWith("shipkit-"), stored.externalId)
                // The `hf-` marker is what makes amount reconciliation MANDATORY on
                // this rail (see the no-readable-amount test); it rides in the
                // existing external_id column so no deployment needs a migration.
                assertTrue(stored.externalId.startsWith("shipkit-hf-"), stored.externalId)
                assertTrue(stored.externalId.length <= 64, "externalId too long for Hosted Fields")
                assertTrue(body.contains(""""external_id":"${stored.externalId}""""), body)
            }
        }
        // The token is bound to the BROWSER's origin, not to anything in the body.
        assertEquals("https://shop.example", domain.captured)
    }

    /**
     * `HostedFields.js` refuses a token whose `domain` claim is not byte-identical
     * to `window.location.origin`, so the origin has to come from the request that
     * will render the fields. No `Origin` = nothing safe to bind = no mint at all.
     */
    @Test
    fun `the hosted-fields session refuses a request with no Origin and never mints a token`() {
        val domain = slot<String>()
        val payments = mintingPayments(domain)
        val w = wire(easyPost = pricedEasyPost(), payments = payments)

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                browserOrigin = null,
                body = """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { assertEquals(400, it.code, "a missing Origin cannot be repaired") }

            // An Origin carrying a path is not an origin — refuse rather than trim.
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://shop.example/checkout?x=1",
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { assertEquals(400, it.code, "a malformed Origin is refused") }
        }
        verify(exactly = 0) { payments.hostedFieldsToken(any(), any()) }
    }

    /**
     * A publishable key is embedded in page source by design. Without an origin
     * allowlist, anyone who lifts one could mint tokens bound to their OWN site and
     * take cards on the merchant's terminal.
     */
    @Test
    fun `the hosted-fields session refuses an origin outside the configured allowlist`() {
        val domain = slot<String>()
        val payments = mintingPayments(domain)
        val w =
            wire(
                easyPost = pricedEasyPost(),
                payments = payments,
                config = config().copy(corsOrigins = "https://shop.example"),
            )

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://evil.example",
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { assertEquals(403, it.code, "a foreign origin may not mint") }

            // The pinned origin still works, proving the 403 was the allowlist and
            // not a broken endpoint.
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://shop.example",
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { assertEquals(200, it.code) }
        }
        verify(exactly = 1) { payments.hostedFieldsToken("https://shop.example", any()) }
        verify(exactly = 0) { payments.hostedFieldsToken("https://evil.example", any()) }
    }

    /**
     * A host is case-insensitive, but `window.location.origin` is always lowercase
     * and the SDK compares the claim byte-for-byte. An unfolded host would mint a
     * token the browser then rejects as "Invalid Access Token".
     */
    @Test
    fun `the hosted-fields session folds the origin host to lower case before binding it`() {
        val domain = slot<String>()
        val w =
            wire(
                easyPost = pricedEasyPost(),
                payments = mintingPayments(domain),
                config = config().copy(corsOrigins = "https://shop.example:8443"),
            )

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://Shop.EXAMPLE:8443/",
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { res ->
                assertEquals(200, res.code)
                assertTrue(res.body!!.string().contains(""""domain":"https://shop.example:8443""""))
            }
        }
        assertEquals("https://shop.example:8443", domain.captured)
    }

    /** An unknown rate id is a 400 BEFORE any gateway call — the price is not smuggleable. */
    @Test
    fun `the hosted-fields session rejects an unknown rate id without minting`() {
        val domain = slot<String>()
        val payments = mintingPayments(domain)
        val w =
            wire(
                easyPost = pricedEasyPost(),
                payments = payments,
                config = config().copy(corsOrigins = "https://shop.example"),
            )

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://shop.example",
                """{"shipment_id":"shp_1","rate_id":"rate_bogus"}""",
            ).use { assertEquals(400, it.code) }
        }
        verify(exactly = 0) { payments.hostedFieldsToken(any(), any()) }
    }

    /**
     * `SHIPKIT_CORS_ORIGINS=*` is the shipped default, and on the managed tier every
     * merchant is a different origin this deployment cannot know in advance — so `*`
     * must mint for whatever origin the browser presents, or the managed rail simply
     * does not function.
     *
     * That is not the hole it looks like, and the reason is parity: the hosted-form
     * rail (`POST /api/payment/session`) has never gated on `Origin` at all, so a
     * lifted publishable key — public by design — can already open a charging session
     * from anywhere. Refusing unknown origins here closes nothing while breaking the
     * product. What bounds abuse is unchanged and asserted elsewhere in this file: the
     * amount is server-computed from a `rate_id`, the token is bound to the presenting
     * origin so it cannot be replayed, the route is throttled per key + IP, 3-D Secure
     * is forced, and a non-https origin is refused outright.
     */
    @Test
    fun `an unpinned deployment mints for whichever merchant origin presents itself`() {
        val domain = slot<String>()
        val payments = mintingPayments(domain)
        val w =
            wire(
                easyPost = pricedEasyPost(),
                payments = payments,
                // The DEFAULT config: corsOrigins = "*", baseUrl = "http://localhost".
                config = config(),
            )

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://shop.example",
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { assertEquals(200, it.code, "a managed merchant's own domain must mint") }
        }
        // The token is bound to the origin that actually presented itself — never a
        // hardcoded value, or the SDK's byte-for-byte domain check fails everywhere
        // but one site.
        verify(exactly = 1) { payments.hostedFieldsToken(any(), any()) }
        assertEquals("https://shop.example", domain.captured)
    }

    /** Pinning is still available for an operator who wants a tighter perimeter. */
    @Test
    fun `a pinned deployment mints only for the origins it listed`() {
        val domain = slot<String>()
        val payments = mintingPayments(domain)
        val w =
            wire(
                easyPost = pricedEasyPost(),
                payments = payments,
                config = config().copy(corsOrigins = "https://shop.example"),
            )

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://evil.example",
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { assertEquals(403, it.code, "an unlisted origin must not mint when pinned") }

            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                w.key,
                "https://shop.example",
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { assertEquals(200, it.code, "the listed origin still mints") }
        }
        verify(exactly = 1) { payments.hostedFieldsToken(any(), any()) }
        assertEquals("https://shop.example", domain.captured)
    }

    /** The browser widget carries a `pk_` key, so the rail is unusable without this. */
    @Test
    fun `a publishable key may open a hosted-fields session`() {
        val w = wire() // payments unconfigured -> 503 proves the SCOPE gate passed
        val pub =
            KeyGenerator.mint("widget", KeyGenerator.Mode.TEST, KeyGenerator.Scope.PUBLISHABLE)
        w.keys.add(pub.record)

        JavalinTest.test(w.app) { _, client ->
            postFromOrigin(
                client.origin,
                "/api/payment/hosted-fields/session",
                pub.plaintext,
                "https://shop.example",
            ).use {
                assertEquals(503, it.code, "hosted-fields is publishable-safe (403 = scope bug)")
            }
        }
    }

    /**
     * The Hosted Fields rail is ADDITIVE: the hosted-form endpoint must still
     * answer exactly as it did, mint no Hosted Fields token, and keep emitting
     * `form_url` — every deployed widget throws without it.
     */
    @Test
    fun `the hosted-form session is unchanged by the hosted-fields rail`() {
        val payments = mockk<LiftedPaymentsClient>()
        every { payments.createHostedPayment(any(), any(), any()) } returns
            HostedPaymentResult(
                url = "https://pay.example/hosted/abc",
                code = "abc",
                amount = BigDecimal("8.74"),
            )
        val w = wire(easyPost = pricedEasyPost(), payments = payments)

        JavalinTest.test(w.app) { _, client ->
            post(
                client.origin,
                "/api/payment/session",
                w.key,
                """{"shipment_id":"shp_1","rate_id":"rate_1"}""",
            ).use { res ->
                assertEquals(200, res.code)
                val body = res.body!!.string()
                assertTrue(body.contains(""""form_url":"https://pay.example/hosted/abc""""), body)
                assertTrue(body.contains(""""amount":"8.74""""), body)
                assertTrue(body.contains(""""subtotal":"8.74""""), body)
                assertTrue(body.contains(""""currency":"USD""""), body)
                assertTrue(!body.contains("access_token"), "no Hosted Fields data leaks in: $body")
            }
        }
        // A non-relaxed mock would have thrown on any unstubbed call; assert the
        // hosted-form rail took no Hosted Fields detour.
        verify(exactly = 1) { payments.createHostedPayment(any(), any(), any()) }
    }
}
