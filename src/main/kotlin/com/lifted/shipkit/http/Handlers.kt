package com.lifted.shipkit.http

import com.easypost.exception.EasyPostException
import com.lifted.shipkit.config.ShipKitConfig
import com.lifted.shipkit.events.LabelPurchasedEvent
import com.lifted.shipkit.events.UsageEventEmitter
import com.lifted.shipkit.model.BoughtLabel
import com.lifted.shipkit.model.LabelRecord
import com.lifted.shipkit.model.MarkupConfig
import com.lifted.shipkit.model.PaymentSession
import com.lifted.shipkit.model.TrackingRecord
import com.lifted.shipkit.payments.LiftedPaymentsClient
import com.lifted.shipkit.security.ApiKeyStore
import com.lifted.shipkit.security.KeyGenerator
import com.lifted.shipkit.security.RateLimiter
import com.lifted.shipkit.shipping.EasyPostService
import com.lifted.shipkit.sms.SmsVerifier
import com.lifted.shipkit.store.LabelStore
import com.lifted.shipkit.util.PhoneNumbers
import io.javalin.http.Context
import org.slf4j.LoggerFactory
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * All HTTP request handlers. Each handler is a thin adapter: it parses the
 * request, delegates to a service, and serializes a JSON response using the
 * canonical snake_case response contract. Business logic lives in
 * [EasyPostService], [LiftedPaymentsClient], and [LabelStore].
 *
 * Optional features degrade gracefully: if EasyPost, Lifted Payments, or SMS
 * verification is not configured, the relevant endpoints return HTTP 503 with a
 * clear message rather than failing obscurely.
 */
class Handlers(
    private val config: ShipKitConfig,
    private val store: LabelStore,
    private val easyPost: EasyPostService?,
    private val payments: LiftedPaymentsClient?,
    private val sms: SmsVerifier,
    private val apiKeys: ApiKeyStore,
    private val events: UsageEventEmitter = UsageEventEmitter.DISABLED,
) {
    private val log = LoggerFactory.getLogger(Handlers::class.java)

    /**
     * Denial-of-wallet throttle for the browser-published (publishable-key) paid
     * paths. Held on the (singleton) [Handlers] so its windows persist across
     * requests. Disabled when [ShipKitConfig.rateLimitPerMinute] is not positive.
     */
    private val rateLimiter = RateLimiter(config.rateLimitPerMinute)

    // ---- API-key authentication ---------------------------------------------

    /**
     * Gate for the `/api` surface. Called from Javalin's `before` filter: every
     * `/api` route requires a valid, non-revoked API key in the
     * `ShipKit-Api-Key` header — **except** two machine-to-machine paths that
     * authenticate by other means and which an API-key holder does not drive:
     *
     *  - `GET /api/health` — an unauthenticated liveness/readiness probe.
     *  - `POST /api/webhook/easypost` — authenticated by EasyPost's HMAC-SHA256
     *    signature (a strictly stronger, origin-bound scheme); EasyPost cannot
     *    send a ShipKit key, so requiring one here would make the webhook
     *    permanently un-callable.
     *  - `GET /api/payment/return/{sessionId}` — the 3-D Secure return leg. The
     *    gateway sends the **cardholder's browser** here as a top-level
     *    navigation once the hosted form is done, and a browser redirect cannot
     *    carry a `ShipKit-Api-Key` header, so gating it made the buyer land on a
     *    raw `401` JSON body at the end of every card payment. It is safe to
     *    expose because it authorizes nothing and reads nothing: it ignores the
     *    entire query string (which is attacker-controllable) and redirects to
     *    the configured [ShipKitConfig.baseUrl] — a fixed value, never a
     *    user-supplied URL, so it is not an open redirect. The charge itself is
     *    still only ever confirmed server-side via `/api/payment/status`, which
     *    remains authenticated.
     *
     * The presented key is hashed and looked up in constant time (see
     * [KeyGenerator.verify]); the full key is never logged. On success the key's
     * `last_used_at` is stamped.
     *
     * A **publishable** key (`pk_…`) is additionally confined to the customer
     * rating + 3-D Secure payment flow: it is safe to embed in a browser because
     * it cannot reach the privileged actions (direct label buy, batch, customs,
     * markup writes, maintenance, admin, key management). A **secret** key (`sk_…`)
     * reaches everything.
     *
     * Throws [ApiKeyRejected] (mapped to `401`/`403` by [buildApp]) when the
     * request is not authorized; returns normally when it may proceed.
     */
    fun authenticateApiKey(ctx: Context) {
        // CORS preflight carries no custom headers and authenticates nothing —
        // it must never be rejected, or cross-origin (managed/CDN) use breaks.
        if (ctx.method() == io.javalin.http.HandlerType.OPTIONS) return

        val path = ctx.path()
        if (path == "/api/health" || path == "/api/webhook/easypost") return
        // Browser-delivered 3-D Secure return leg — see the doc comment above.
        // Exact-prefix + non-empty remainder so only the `{sessionId}` route is
        // opened, never a sibling that merely starts with the same characters.
        if (ctx.method() == io.javalin.http.HandlerType.GET &&
            path.startsWith(PAYMENT_RETURN_PREFIX) &&
            path.length > PAYMENT_RETURN_PREFIX.length
        ) {
            return
        }

        // Managed-deployment alternative for the control-plane surface ONLY
        // (the markup write + the /api/config/keys provisioning routes): a
        // hosting control plane may authenticate with the
        // SHIPKIT_MANAGED_CONFIG_TOKEN bearer token instead of an API key.
        // Fail closed: when the env is unset the bearer path does not exist and
        // the request falls through to the normal API-key requirement (401
        // without a key).
        if (isManagedBearerRoute(ctx.method(), path) && managedConfigTokenAccepted(ctx)) {
            return
        }

        val presented = ctx.header(API_KEY_HEADER)?.trim()
        if (presented.isNullOrEmpty()) {
            throw ApiKeyRejected(401, "Missing API key. Send it in the '$API_KEY_HEADER' header.")
        }
        val record = apiKeys.findByHash(KeyGenerator.sha256Hex(presented))
        // Re-verify in constant time even after the hash lookup, so a valid record
        // is confirmed against the presented key without any early-exit compare.
        if (record == null || record.revoked || !KeyGenerator.verify(presented, record.hash)) {
            throw ApiKeyRejected(401, "Invalid or revoked API key.")
        }
        apiKeys.touchLastUsed(record.id)

        // Non-secret display prefix (e.g. `pk_live_abc123`) identifying the caller
        // for usage events and logs — NEVER the full key.
        ctx.attribute(API_KEY_PREFIX_ATTR, record.prefix)

        // Scope gate: a browser-publishable key may only drive the customer flow.
        if (record.scope == KeyGenerator.Scope.PUBLISHABLE &&
            !isPublishableSafe(ctx.method(), path)
        ) {
            throw ApiKeyRejected(
                403,
                "This endpoint requires a secret API key (sk_…). A publishable key " +
                    "(pk_…) may only rate shipments and run the 3-D Secure payment flow.",
            )
        }

        // Denial-of-wallet throttle: a publishable key is embedded in page source by
        // design, so a lifted key could otherwise loop the EasyPost-billed / gateway
        // paid paths for free. Limit per (key id + client IP). Secret keys are
        // server-side/trusted and are never limited here.
        if (record.scope == KeyGenerator.Scope.PUBLISHABLE &&
            rateLimiter.enabled &&
            isRateLimitedPath(ctx.method(), path) &&
            !rateLimiter.tryAcquire("${record.id}|${ctx.ip()}")
        ) {
            throw ApiKeyRejected(429, "Rate limit exceeded. Please slow down and retry shortly.")
        }
    }

    /**
     * The subset of the publishable-key allowlist that costs money or upstream quota
     * — EasyPost address verification / shipment rating, and the Lifted Payments
     * session / status / label-purchase calls. These are throttled per publishable
     * key + IP; the read-only tier/return endpoints are not.
     */
    private fun isRateLimitedPath(
        method: io.javalin.http.HandlerType,
        path: String,
    ): Boolean =
        when (method) {
            io.javalin.http.HandlerType.POST -> {
                path == "/api/address/verify" ||
                    path == "/api/shipment/create" ||
                    path == "/api/shipment/smartrates" ||
                    path == "/api/payment/session" ||
                    // Minting a Hosted Fields token is a paid gateway call reachable
                    // from an embedded publishable key — throttle it like the rest.
                    path == HOSTED_FIELDS_SESSION_PATH ||
                    path.startsWith("/api/payment/purchase-label/")
            }

            io.javalin.http.HandlerType.GET -> {
                path.startsWith("/api/payment/status/")
            }

            else -> {
                false
            }
        }

    /**
     * The allowlist a publishable (`pk_…`) key may reach — exactly the widget's
     * customer journey: verify an address, rate a shipment, open a payment
     * session, poll its status (+ the 3-DS return landing), and buy the label the
     * customer just paid for. Everything else under `/api` is secret-only.
     */
    private fun isPublishableSafe(
        method: io.javalin.http.HandlerType,
        path: String,
    ): Boolean =
        when (method) {
            io.javalin.http.HandlerType.POST -> {
                path == "/api/address/verify" ||
                    path == "/api/shipment/create" ||
                    path == "/api/shipment/smartrates" ||
                    path == "/api/payment/session" ||
                    // The Hosted Fields rail is the SAME customer journey, just a
                    // different card-entry model — the browser widget drives it.
                    path == HOSTED_FIELDS_SESSION_PATH ||
                    path.startsWith("/api/payment/purchase-label/")
            }

            io.javalin.http.HandlerType.GET -> {
                path.startsWith("/api/payment/status/") ||
                    path.startsWith("/api/payment/return/") ||
                    // Non-secret pricing/tier config — safe for the browser widget.
                    path == "/api/config/tier"
            }

            else -> {
                false
            }
        }

    /**
     * The routes on which the managed control-plane bearer token
     * (`SHIPKIT_MANAGED_CONFIG_TOKEN`) is accepted as an alternative to an API
     * key: the markup write plus the `/api/config/keys` provisioning surface.
     * Every other `/api` route ignores the bearer token entirely.
     */
    private fun isManagedBearerRoute(
        method: io.javalin.http.HandlerType,
        path: String,
    ): Boolean =
        when (method) {
            io.javalin.http.HandlerType.POST -> {
                path == "/api/config/markup" || path == "/api/config/keys"
            }

            io.javalin.http.HandlerType.GET -> {
                path == "/api/config/keys"
            }

            io.javalin.http.HandlerType.DELETE -> {
                path.startsWith("/api/config/keys/")
            }

            else -> {
                false
            }
        }

    /**
     * True iff the request carries `Authorization: Bearer <token>` matching the
     * configured [ShipKitConfig.managedConfigToken]. Compared in constant time
     * (SHA-256 digests via [MessageDigest.isEqual], as API keys are). When no
     * token is configured this is **always** false — the bearer path is
     * disabled, never open.
     */
    private fun managedConfigTokenAccepted(ctx: Context): Boolean {
        val expected = config.managedConfigToken ?: return false
        val header = ctx.header("Authorization") ?: return false
        // RFC 7235: the auth scheme name is case-insensitive.
        if (!header.regionMatches(0, BEARER_PREFIX, 0, BEARER_PREFIX.length, ignoreCase = true)) {
            return false
        }
        val presented = header.substring(BEARER_PREFIX.length).trim()
        if (presented.isEmpty()) return false
        return MessageDigest.isEqual(
            KeyGenerator.sha256Hex(presented).toByteArray(Charsets.US_ASCII),
            KeyGenerator.sha256Hex(expected).toByteArray(Charsets.US_ASCII),
        )
    }

    // ---- Shipping ------------------------------------------------------------

    /** Verify a destination address; emits `{verified, address, residential, errors}`. */
    fun verifyAddress(ctx: Context) =
        withShipping(ctx) { service ->
            val r = service.verifyAddress(ctx.bodyMap())
            ctx.json(
                mapOf(
                    "verified" to r.verified,
                    "address" to
                        mapOf(
                            "name" to r.name,
                            "company" to r.company,
                            "street1" to r.street1,
                            "street2" to r.street2,
                            "city" to r.city,
                            "state" to r.state,
                            "zip" to r.zip,
                            "country" to r.country,
                            "phone" to r.phone,
                        ),
                    "residential" to r.residential,
                    "errors" to r.verificationErrors,
                ),
            )
        }

    /** Rate a shipment; emits `{id, rates:[…], messages:[…]}` with money as strings. */
    fun createShipment(ctx: Context) =
        withShipping(ctx) { service ->
            val body = ctx.bodyMap()

            @Suppress("UNCHECKED_CAST")
            val quote =
                service.createShipment(
                    fromAddress =
                        body["from"] as? Map<String, Any?>
                            ?: body["from_address"] as? Map<String, Any?> ?: emptyMap(),
                    toAddress =
                        body["to"] as? Map<String, Any?>
                            ?: body["to_address"] as? Map<String, Any?> ?: emptyMap(),
                    parcel = body["parcel"] as? Map<String, Any?> ?: emptyMap(),
                    options = body["options"],
                    markup = store.getMarkupConfig(),
                )
            ctx.json(
                mapOf(
                    "id" to quote.id,
                    "rates" to
                        quote.rates.map {
                            mapOf(
                                "id" to it.id,
                                "carrier" to it.carrier,
                                "service" to it.service,
                                "rate" to it.rate,
                                "currency" to it.currency,
                                "delivery_days" to it.deliveryDays,
                            )
                        },
                    "messages" to
                        quote.messages.map {
                            mapOf(
                                "carrier" to it.carrier,
                                "type" to it.type,
                                "message" to it.message,
                            )
                        },
                ),
            )
        }

    fun smartRates(ctx: Context) =
        withShipping(ctx) { service ->
            val shipmentId =
                ctx.bodyMap()["shipment_id"] as? String
                    ?: return@withShipping fail(ctx, 400, "shipment_id is required")
            ctx.json(
                mapOf(
                    "shipment_id" to shipmentId,
                    "rates" to service.estimatedDeliveryDates(shipmentId),
                ),
            )
        }

    /** Low-level direct label buy (self-host backends that gate payment themselves). */
    fun buyLabel(ctx: Context) =
        withShipping(ctx) { service ->
            val body = ctx.bodyMap()
            val shipmentId =
                body["shipment_id"] as? String
                    ?: return@withShipping fail(ctx, 400, "shipment_id is required")
            val rateId = body["rate_id"] as? String
            val endShipperId = (body["end_shipper_id"] as? String) ?: store.getEndShipperId()
            val bought = service.buyLabel(shipmentId, rateId, endShipperId)
            ctx.json(
                mapOf(
                    "id" to bought.shipmentId,
                    "tracking_code" to (bought.trackingCode ?: ""),
                    "label_url" to (bought.labelUrl ?: ""),
                    "qr_code_url" to bought.qrCodeUrl,
                    "carrier" to bought.carrier,
                    "service" to bought.service,
                    "status" to (bought.status ?: ""),
                ),
            )
        }

    fun batchCreate(ctx: Context) =
        withShipping(ctx) { service ->
            @Suppress("UNCHECKED_CAST")
            val ids =
                ctx.bodyMap()["shipment_ids"] as? List<String>
                    ?: return@withShipping fail(ctx, 400, "shipment_ids is required")
            ctx.json(service.createAndBuyBatch(ids))
        }

    fun scanFormCreate(ctx: Context) =
        withShipping(ctx) { service ->
            val batchId =
                ctx.bodyMap()["batch_id"] as? String
                    ?: return@withShipping fail(ctx, 400, "batch_id is required")
            ctx.json(service.createScanForm(batchId))
        }

    fun customsCreate(ctx: Context) =
        withShipping(ctx) { service ->
            ctx.json(service.createCustomsInfo(ctx.bodyMap()))
        }

    fun getEndShipper(ctx: Context) {
        val id = store.getEndShipperId()
        ctx.json(mapOf("success" to true, "end_shipper_id" to id, "configured" to (id != null)))
    }

    fun createEndShipper(ctx: Context) =
        withShipping(ctx) { service ->
            val result = service.createEndShipper(ctx.bodyMap())
            store.setEndShipperId(result.id)
            ctx.json(
                mapOf(
                    "success" to true,
                    "end_shipper_id" to result.id,
                    "name" to result.name,
                    "company" to result.company,
                ),
            )
        }

    /**
     * EasyPost tracking webhook receiver. Verifies `X-Hmac-Signature` before
     * trusting anything: `hmac-sha256-hex=` + hex HMAC-SHA256 over the RAW request
     * bytes, keyed by the NFKD-normalized webhook secret, compared in constant
     * time. An unverifiable or forged event is rejected — never processed.
     *
     * Once verified, a `tracker.*` event's latest state (status, status_detail,
     * carrier, est_delivery_date, event timestamp) is persisted keyed by tracking
     * code so `/api/tracking/{trackingCode}` can surface the current lifecycle. A
     * malformed body or a non-tracking / unmatched event is a graceful no-op that
     * still returns `200` (the provider treats any 2xx as delivered and will not
     * retry); a persistence failure is NOT swallowed — it propagates to a `5xx` so
     * EasyPost retries rather than silently dropping the event.
     */
    fun webhook(ctx: Context) {
        val secret =
            config.easyPostWebhookSecret
                ?: return fail(ctx, 503, "Webhook verification is not configured")
        val provided =
            ctx.header("X-Hmac-Signature")
                ?: return fail(ctx, 401, "Missing X-Hmac-Signature")
        if (!hmacMatches(secret, ctx.bodyAsBytes(), provided)) {
            log.warn("Rejected EasyPost webhook with invalid signature")
            fail(ctx, 401, "Invalid webhook signature")
            return
        }
        // Parse defensively: a malformed body must not crash the endpoint (still
        // 200, as the provider expects). A store failure inside persistTracking,
        // however, deliberately propagates so the event is retried, not lost.
        runCatching { ctx.bodyMap() }.onSuccess { event ->
            log.info(
                "Verified tracking webhook: {}",
                event["description"] ?: event["object"] ?: "event",
            )
            persistTracking(event)
        }
        ctx.status(200).result("Event received")
    }

    /**
     * Persist the tracking state carried by a verified EasyPost tracker event. The
     * Tracker object rides in the top-level `result`; a `tracking_code` is required
     * to key the row. An event without one (a non-tracking event, or a payload that
     * simply does not carry a tracker) is ignored — a safe no-op, not an error.
     */
    private fun persistTracking(event: Map<String, Any?>) {
        @Suppress("UNCHECKED_CAST")
        val result = event["result"] as? Map<String, Any?> ?: return
        val trackingCode =
            (result["tracking_code"] as? String)?.takeIf { it.isNotBlank() } ?: return
        val record =
            TrackingRecord(
                trackingCode = trackingCode,
                status = result["status"] as? String,
                statusDetail = result["status_detail"] as? String,
                carrier = result["carrier"] as? String,
                estDeliveryDate = result["est_delivery_date"] as? String,
                shipmentId = result["shipment_id"] as? String,
                // Provider event timestamp: the tracker's own updated_at, else the
                // envelope's created_at. Opaque ISO string, stored as-is.
                eventAt = (result["updated_at"] as? String) ?: (event["created_at"] as? String),
            )
        store.saveTrackingUpdate(record)
        log.info(
            "Persisted tracking update {} status={} carrier={}",
            trackingCode,
            record.status,
            record.carrier,
        )
    }

    /**
     * Report the latest stored carrier tracking state for a tracking code,
     * persisted from verified EasyPost tracker webhooks. `404` when no event has
     * been received yet. Secret-key only (not in the publishable allowlist) — a
     * merchant read, not part of the browser widget flow.
     */
    fun getTracking(ctx: Context) {
        val record = store.getTracking(ctx.pathParam("trackingCode"))
        if (record != null) {
            ctx.json(mapOf("success" to true, "tracking" to record.toMap()))
        } else {
            ctx.status(404).json(error("No tracking status recorded for this code yet"))
        }
    }

    private fun hmacMatches(
        secret: String,
        rawBody: ByteArray,
        provided: String,
    ): Boolean {
        val key = Normalizer.normalize(secret, Normalizer.Form.NFKD).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val hex = mac.doFinal(rawBody).joinToString("") { "%02x".format(it) }
        val expected = "hmac-sha256-hex=$hex"
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8),
        )
    }

    // ---- Payments (Lifted Payments 3-D Secure) -------------------------------

    /**
     * The **server-authoritative** money for one payment session. Every field is
     * derived from the rate id + the merchant's markup + the tier-2 surcharge
     * config; nothing here can come from the request body.
     *
     * @param subtotal     carrier rate + merchant markup (the shipping price).
     * @param surchargeFee the tier-2 buyer surcharge, or `null` when disabled.
     * @param amount       what the card is charged: [subtotal] + surcharge.
     * @param baseRate     the raw carrier rate, persisted for the label buy.
     * @param currency     the rate's currency (always USD by the time this exists).
     */
    private class SessionQuote(
        val subtotal: BigDecimal,
        val surchargeFee: BigDecimal?,
        val amount: BigDecimal,
        val baseRate: BigDecimal,
        val currency: String,
    )

    /**
     * Price a selected rate for a payment session, or write the failure response
     * and return `null`. Shared verbatim by the hosted-form
     * ([paymentSession]) and Hosted Fields ([hostedFieldsSession]) rails so the two
     * can never charge different money for the same rate — the amount is computed
     * exactly once, here, from the rate id and never from the client's body.
     *
     * Exact BigDecimal throughout (HALF_UP, 2dp): the total is what the 3-D Secure
     * authorization runs against and what the gateway's own amount is reconciled
     * to before a label is bought.
     */
    private fun quoteSession(
        ctx: Context,
        service: EasyPostService,
        shipmentId: String,
        rateId: String,
    ): SessionQuote? {
        // Authoritative amount: rate + markup, never the client's number.
        val quote =
            try {
                service.priceRate(shipmentId, rateId, store.getMarkupConfig())
            } catch (e: IllegalArgumentException) {
                fail(ctx, 400, e.message ?: "Invalid rate_id")
                return null
            }
        if (!quote.currency.equals("USD", ignoreCase = true)) {
            fail(ctx, 400, "Only USD rates can be charged (got ${quote.currency})")
            return null
        }
        // `subtotal` is the shipping price (carrier rate + merchant markup).
        // The amount the card is actually charged is that plus the tier-2 buyer
        // surcharge when enabled (3.75% + $0.15) — off by default, so the total
        // equals the subtotal.
        val subtotal = BigDecimal(quote.amount)
        val surchargeFee = if (config.surcharge.enabled) config.surcharge.feeOn(subtotal) else null
        return SessionQuote(
            subtotal = subtotal,
            surchargeFee = surchargeFee,
            amount = config.surcharge.applyTo(subtotal),
            baseRate = quote.baseRate,
            currency = quote.currency.uppercase(),
        )
    }

    /** The itemized surcharge block both session responses emit, byte-identical. */
    private fun surchargeBlock(surchargeFee: BigDecimal?): Map<String, Any?> =
        mapOf(
            "enabled" to config.surcharge.enabled,
            "amount" to (surchargeFee?.toPlainString() ?: "0.00"),
            "percentage" to config.surcharge.percentage.toPlainString(),
            "fixed_cents" to config.surcharge.fixedCents,
        )

    /**
     * Open a 3-D Secure payment session for a selected rate. The charge amount is
     * computed **server-side** from the rate id + merchant markup — any
     * client-supplied amount is ignored, so a customer can never set their own
     * price. Emits `{session_id, form_url, amount, currency, expires_at}`.
     */
    fun paymentSession(ctx: Context) =
        withPayments(ctx) { client ->
            val service =
                easyPost
                    ?: return@withPayments fail(
                        ctx,
                        503,
                        "Shipping is not configured (set EASYPOST_API_KEY)",
                    )
            val body = ctx.bodyMap()
            val shipmentId =
                body["shipment_id"] as? String
                    ?: return@withPayments fail(ctx, 400, "shipment_id is required")
            val rateId =
                body["rate_id"] as? String
                    ?: return@withPayments fail(ctx, 400, "rate_id is required")

            val quote =
                quoteSession(ctx, service, shipmentId, rateId) ?: return@withPayments

            val sessionId = UUID.randomUUID().toString()
            val createdAt = System.currentTimeMillis()
            val externalId = "shipkit-$createdAt-$sessionId"
            // Advertised expiry derives from the SAME window enforced at purchase
            // time (isPaymentWindowOpen), so the two can never drift apart.
            val expiresAt =
                Instant
                    .ofEpochMilli(createdAt)
                    .plus(PAYMENT_WINDOW_MINUTES, ChronoUnit.MINUTES)
                    .toString()

            val result =
                try {
                    client.createHostedPayment(
                        amount = quote.amount,
                        externalId = externalId,
                        returnUrl = "${config.baseUrl}/api/payment/return/$sessionId",
                    )
                } catch (e: IOException) {
                    log.warn("Hosted-form creation failed: {}", e.message)
                    return@withPayments fail(
                        ctx,
                        502,
                        "Could not open a payment session; please retry",
                    )
                }

            store.savePaymentSession(
                PaymentSession(
                    sessionId = sessionId,
                    amount = quote.amount.toDouble(),
                    description = body["description"] as? String ?: "Shipping Label Purchase",
                    externalId = externalId,
                    createdAt = createdAt,
                    shipmentId = shipmentId,
                    rateId = rateId,
                    paidBaseRate = quote.baseRate.toDouble(),
                    currency = quote.currency,
                    endShipperId = body["end_shipper_id"] as? String,
                ),
            )
            ctx.json(
                mapOf(
                    "session_id" to sessionId,
                    "form_url" to result.url,
                    // `amount` is the total charged (subtotal + surcharge). The
                    // widget reads this; it stays a decimal string.
                    "amount" to quote.amount.toPlainString(),
                    "subtotal" to quote.subtotal.toPlainString(),
                    "surcharge" to surchargeBlock(quote.surchargeFee),
                    "currency" to quote.currency,
                    "expires_at" to expiresAt,
                ),
            )
        }

    /**
     * Open a **Hosted Fields** 3-D Secure payment session — the opt-in alternative
     * to [paymentSession]'s redirect-to-a-hosted-form rail. Same request shape
     * (`{shipment_id, rate_id}`), same server-computed amount, same
     * [PaymentSession] row and `externalId` scheme, so `/api/payment/status/{id}`
     * and `/api/payment/purchase-label/{id}` verify and spend it unchanged.
     *
     * WHY this exists: the hosted-form rail with `threeds:"Required"` fails
     * platform-side at submit ("could not validate jwt token") and never issues the
     * 3-D Secure check, so a merchant on a forced-3DS terminal cannot complete a
     * payment through it. Hosted Fields mints its own short-lived token and runs
     * 3-D Secure in-page instead. Card data still never touches this page or this
     * server — the fields are cross-origin iframes owned by the gateway.
     *
     * ORIGIN BINDING is the load-bearing security property here. The minted JWT
     * carries a `domain` claim and the browser SDK refuses to run unless that claim
     * equals `window.location.origin` exactly, so the domain MUST come from the
     * request's `Origin` header — never the body (a client-chosen domain is a
     * client-chosen victim) and never a hardcoded value (which would break every
     * merchant origin but one). A missing or malformed `Origin` is a `400`, and
     * a non-https origin (loopback excepted) is refused outright. When the
     * operator has pinned `SHIPKIT_CORS_ORIGINS` to an explicit list, an origin
     * outside it is a `403`; under the default `*` any valid origin may mint,
     * which is what makes the managed tier — every merchant on its own domain —
     * work at all. See [isAllowedHostedFieldsOrigin] for why that is not the
     * weak point it looks like.
     *
     * The amount is NOT bound by the mint — Hosted Fields takes it in the browser.
     * Server authority therefore rests, exactly as before, on the persisted
     * [PaymentSession.amount] plus the gateway-amount reconciliation and the
     * mandatory liability shift in [purchaseLabelForSessionEndpoint]. Nothing here
     * may relax either.
     *
     * Emits `{session_id, access_token, script_url, external_id, domain, amount,
     * subtotal, surcharge{…}, currency, expires_at}`.
     */
    fun hostedFieldsSession(ctx: Context) =
        withPayments(ctx) { client ->
            val service =
                easyPost
                    ?: return@withPayments fail(
                        ctx,
                        503,
                        "Shipping is not configured (set EASYPOST_API_KEY)",
                    )
            val body = ctx.bodyMap()
            val shipmentId =
                body["shipment_id"] as? String
                    ?: return@withPayments fail(ctx, 400, "shipment_id is required")
            val rateId =
                body["rate_id"] as? String
                    ?: return@withPayments fail(ctx, 400, "rate_id is required")

            val origin =
                normalizeOrigin(ctx.header("Origin"))
                    ?: return@withPayments fail(
                        ctx,
                        400,
                        "An Origin header is required to mint a Hosted Fields token, " +
                            "and must be a bare scheme://host[:port] origin.",
                    )
            if (!isAllowedHostedFieldsOrigin(origin)) {
                return@withPayments fail(
                    ctx,
                    403,
                    "This origin is not in this deployment's SHIPKIT_CORS_ORIGINS " +
                        "allowlist. Add it, or set SHIPKIT_CORS_ORIGINS=* to mint for " +
                        "any origin (the default).",
                )
            }

            val quote =
                quoteSession(ctx, service, shipmentId, rateId) ?: return@withPayments

            val sessionId = UUID.randomUUID().toString()
            val createdAt = System.currentTimeMillis()
            // Same scheme as the hosted-form rail plus the `hf-` marker, at 61
            // characters inside the Hosted Fields 64-character externalId cap —
            // and the key every downstream verification/purchase step already
            // matches on. The marker is what makes amount reconciliation MANDATORY
            // in purchaseLabelForSessionEndpoint: on this rail the browser supplies
            // the charged amount, so an unreadable gateway amount must refuse the
            // buy rather than fall through. It rides in the existing external_id
            // column, so no deployment needs a schema migration to get the gate.
            val externalId = "$HOSTED_FIELDS_EXTERNAL_ID_PREFIX$createdAt-$sessionId"
            val expiresAt =
                Instant
                    .ofEpochMilli(createdAt)
                    .plus(PAYMENT_WINDOW_MINUTES, ChronoUnit.MINUTES)
                    .toString()

            val token =
                try {
                    client.hostedFieldsToken(origin, HOSTED_FIELDS_TOKEN_MINUTES)
                } catch (e: IOException) {
                    log.warn("Hosted Fields token mint failed: {}", e.message)
                    return@withPayments fail(
                        ctx,
                        502,
                        "Could not open a payment session; please retry",
                    )
                }

            store.savePaymentSession(
                PaymentSession(
                    sessionId = sessionId,
                    amount = quote.amount.toDouble(),
                    description = body["description"] as? String ?: "Shipping Label Purchase",
                    externalId = externalId,
                    createdAt = createdAt,
                    shipmentId = shipmentId,
                    rateId = rateId,
                    paidBaseRate = quote.baseRate.toDouble(),
                    currency = quote.currency,
                    endShipperId = body["end_shipper_id"] as? String,
                ),
            )
            ctx.json(
                mapOf(
                    "session_id" to sessionId,
                    "access_token" to token.accessToken,
                    "script_url" to client.hostedFieldsScriptUrl,
                    // The browser passes this straight into HostedFields.create so
                    // the charge lands on the row this server just persisted.
                    "external_id" to externalId,
                    // Echoed so the widget can compare it to window.location.origin
                    // and report a precise mismatch instead of the SDK's opaque
                    // "Invalid Access Token".
                    "domain" to origin,
                    "amount" to quote.amount.toPlainString(),
                    "subtotal" to quote.subtotal.toPlainString(),
                    "surcharge" to surchargeBlock(quote.surchargeFee),
                    "currency" to quote.currency,
                    "expires_at" to expiresAt,
                ),
            )
        }

    /**
     * Normalize an `Origin` header to a bare `scheme://host[:port]`, or `null`
     * when it is absent or not a usable origin. `null` (the literal RFC 6454
     * opaque origin), a value carrying a path/query, and anything that is not
     * http(s) are all rejected rather than repaired — the value ends up inside a
     * signed token claim, so a lenient parse here is a security bug, not a
     * convenience.
     */
    private fun normalizeOrigin(raw: String?): String? {
        val candidate = raw?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        if (candidate.equals("null", ignoreCase = true)) return null
        val uri =
            try {
                java.net.URI(candidate)
            } catch (e: java.net.URISyntaxException) {
                return null
            }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        // Browsers send the host lowercased and compare `window.location.origin`
        // byte-for-byte, so normalize the case here or the SDK rejects the claim.
        val host = uri.host?.lowercase() ?: return null
        if (!uri.path.isNullOrEmpty() || uri.query != null || uri.fragment != null) return null
        if (uri.userInfo != null) return null
        val port = if (uri.port >= 0) ":${uri.port}" else ""
        return "$scheme://$host$port"
    }

    /**
     * Whether [origin] may have a Hosted Fields token minted for it. Only origins
     * pinned in `SHIPKIT_CORS_ORIGINS` (plus this deployment's own `baseUrl`)
     * qualify — a publishable key is embedded in page source by design, so without
     * this an attacker who lifts one could mint tokens bound to their own site and
     * take cards on the merchant's terminal.
     *
     * **`*` FAILS CLOSED HERE, deliberately.** `*` is a defensible default for
     * browser-enforced CORS, which only exposes JSON, but it is the wrong default
     * for the sole gate on a credential that authorizes an unbounded card charge:
     * the mint binds no amount (Hosted Fields takes it in the browser), so an
     * unpinned deployment that honoured `*` would lend its terminal to anyone who
     * read the merchant's page source. An unpinned deployment therefore mints only
     * for its own `baseUrl`; the widget falls back to the hosted form on the 403,
     * so nothing else stops working.
     */

    /**
     * Whether [origin] may mint a Hosted Fields token on this deployment.
     *
     * `*` (the default) means **any** origin, matching this deployment's CORS
     * posture and — more to the point — the hosted-form rail, which has never
     * gated on `Origin` at all. That parity is the argument: a publishable key
     * is embedded in page source by design, so anyone holding one can already
     * open a charging session via `POST /api/payment/session` from anywhere.
     * Refusing unknown origins *here* would not close that door; it would only
     * break the managed tier, where every merchant is a different origin that
     * this deployment has no way to know in advance.
     *
     * What actually bounds the abuse, and is unchanged:
     *  - the amount is server-computed from a `rate_id` — no attacker-chosen sums,
     *  - the minted token is bound to this exact origin, so it cannot be replayed
     *    on another site,
     *  - the route is throttled per key + IP as a denial-of-wallet cap,
     *  - 3-D Secure is forced, which is precisely the control that makes card
     *    testing on this rail unattractive,
     *  - the origin is still required to be https (loopback excepted) and a bare
     *    `scheme://host[:port]`, rejected outright otherwise.
     *
     * An operator who wants a tighter perimeter sets an explicit
     * `SHIPKIT_CORS_ORIGINS` list, and then only those origins (plus this
     * deployment's own `baseUrl`) may mint.
     */
    private fun isAllowedHostedFieldsOrigin(origin: String): Boolean {
        if (origin.equals(normalizeOrigin(config.baseUrl), ignoreCase = true)) return true
        val allow = config.corsOrigins.trim()
        if (allow == "*") return true
        return allow
            .split(",")
            .asSequence()
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .any { it.equals(origin, ignoreCase = true) }
    }

    /**
     * 3-D Secure return landing. Deliberately trusts NOTHING in the query string —
     * it only sends the cardholder back to the SPA, which then polls
     * `/api/payment/status` where the charge is verified server-side.
     */
    fun paymentReturn(ctx: Context) {
        ctx.redirect(config.baseUrl.ifBlank { "/" })
    }

    /**
     * Report a payment's status by verifying it **server-side** against Lifted
     * Payments (never from return-URL params). A payment is only `approved` when
     * the gateway approved the charge AND 3-D Secure produced a liability shift.
     * Emits `{status, three_ds:{eci, liability_shift}}`.
     *
     * The 3-D Secure **CAVV** cryptogram is deliberately NOT returned to the client:
     * it is cardholder-authentication data with no reason to leave the server. It is
     * still persisted on the session (`threeDsCavv`) for reconciliation/audit; the
     * widget only consumes `liability_shift`.
     */
    fun paymentStatus(ctx: Context) =
        withPayments(ctx) { client ->
            val session =
                store.getPaymentSession(ctx.pathParam("sessionId"))
                    ?: return@withPayments fail(ctx, 404, "Payment session not found")

            val verification =
                try {
                    client.verifyPayment(session.externalId)
                } catch (e: IOException) {
                    log.warn("Payment verification failed for {}: {}", session.sessionId, e.message)
                    return@withPayments fail(ctx, 502, "Could not verify payment; please retry")
                }

            // A persisted `approved` is the record of a REAL charge and must never
            // be downgraded by a weaker verification read. A saved-card session's
            // externalId is a gateway transaction id (not our externalId shape), so
            // the lookup legitimately finds nothing and returns `pending` — stamping
            // that over `approved` would re-open the charge gate on the saved-card
            // retry path and charge the card a second time.
            val effectiveStatus =
                if (session.status == "approved" && verification.status != "approved") {
                    log.info(
                        "Keeping approved status for {} (verification said {})",
                        session.sessionId,
                        verification.status,
                    )
                    "approved"
                } else {
                    verification.status
                }
            session.status = effectiveStatus
            if (verification.status == "approved" || session.status != "approved") {
                session.threeDsEci = verification.eci
                session.threeDsCavv = verification.cavv
                session.liabilityShift = verification.liabilityShift
            }
            if (effectiveStatus in TERMINAL_STATUSES) {
                session.completedAt = System.currentTimeMillis()
            }
            store.savePaymentSession(session)

            ctx.json(
                mapOf(
                    "status" to effectiveStatus,
                    // CAVV is intentionally omitted — it is auth-only cryptographic
                    // data and never leaves the server (kept on the session for audit).
                    // Report the stored session's 3-D Secure facts — for a kept
                    // `approved` these are the record of the real charge, not the
                    // weaker verification read that was just refused above.
                    "three_ds" to
                        mapOf(
                            "eci" to session.threeDsEci,
                            "liability_shift" to session.liabilityShift,
                        ),
                ),
            )
        }

    /**
     * Buy the label for a paid session. **Idempotent**: once the label exists,
     * every call returns the same label. The purchase is gated on a fresh
     * server-side verification (approved + liability shift), guarded by an atomic
     * claim so a status-poll racing the return callback can never double-buy, and
     * refuses to buy a rate that reprices above what the customer paid.
     * Emits `{label_url, qr_code_url, tracking_code, carrier, service}`.
     */
    fun purchaseLabelForSessionEndpoint(ctx: Context) =
        withPayments(ctx) { client ->
            val sessionId = ctx.pathParam("sessionId")
            val session =
                store.getPaymentSession(sessionId)
                    ?: return@withPayments fail(ctx, 404, "Payment session not found")

            // Idempotent fast path: already purchased → return the same label
            // (allowed even after the charge window closes; it is already paid).
            if (session.labelUrl != null) {
                ctx.json(labelResponse(session))
                return@withPayments
            }

            val service =
                easyPost
                    ?: return@withPayments fail(
                        ctx,
                        503,
                        "Shipping is not configured (set EASYPOST_API_KEY)",
                    )

            // Re-verify server-side every time; never trust a prior/return state.
            val verification =
                try {
                    client.verifyPayment(session.externalId)
                } catch (e: IOException) {
                    return@withPayments fail(ctx, 502, "Could not verify payment; please retry")
                }
            // The purchase DECISION below always uses the fresh verification —
            // never prior state. The persisted record, however, must not regress: a
            // stored `approved` documents a real charge, and stamping a transient
            // `pending` over it re-opens charge gates on retry paths.
            if (!(session.status == "approved" && verification.status != "approved")) {
                session.status = verification.status
                session.threeDsEci = verification.eci
                session.threeDsCavv = verification.cavv
                session.liabilityShift = verification.liabilityShift
                store.savePaymentSession(session)
            }

            if (verification.status != "approved" || !verification.liabilityShift) {
                // Not paid. Now the advertised charge window applies: a stale
                // session must not remain chargeable long after the client was told
                // it expired. (410 first, because "expired" is the more useful
                // answer to a caller polling a dead session.)
                if (!isPaymentWindowOpen(session)) {
                    return@withPayments fail(
                        ctx,
                        410,
                        "Payment session has expired; please start a new checkout",
                    )
                }
                return@withPayments fail(
                    ctx,
                    402,
                    "Payment not approved with a 3-D Secure liability shift (status=${verification.status})",
                )
            }

            // PAST THIS LINE THE CARD IS CHARGED, so the window deliberately does
            // NOT apply. The window exists to kill stale UNPAID sessions, not to
            // strand paid ones: a submit at 29:40 whose issuer challenge lands at
            // 30:20 used to take the money and then 410 the label, with no refund
            // path and a "Start over" button that charges again. The repricing
            // guard (`maxBaseRate`) and the idempotency claim below are what keep a
            // late purchase safe.

            // Amount reconciliation: the gateway's own captured amount must equal
            // the amount we authorized for this session before we spend money on a
            // label.
            val charged = verification.amount
            if (charged == null) {
                // On the Hosted Fields rail the BROWSER supplies the charged amount,
                // so this comparison is the ONLY thing binding the charge to the
                // server-computed quote. An unreadable gateway amount must therefore
                // refuse, not fall through — falling through would let a client that
                // chose `amount:"0.50"` buy a full-price label. The hosted-form rail
                // fixes the amount server-side at form creation, so it keeps the
                // original best-effort behaviour rather than breaking on a gateway
                // record shape this deployment has not seen before.
                if (session.externalId.startsWith(HOSTED_FIELDS_EXTERNAL_ID_PREFIX)) {
                    log.warn(
                        "No readable gateway amount for Hosted Fields session {}; refusing to buy",
                        sessionId,
                    )
                    return@withPayments fail(
                        ctx,
                        402,
                        "Could not confirm the charged amount; refusing to buy",
                    )
                }
            } else {
                val authorized =
                    BigDecimal
                        .valueOf(
                            session.amount,
                        ).setScale(2, RoundingMode.HALF_UP)
                if (charged.setScale(2, RoundingMode.HALF_UP).compareTo(authorized) != 0) {
                    log.warn(
                        "Payment amount mismatch for {} (charged {}, authorized {}); refusing to buy",
                        sessionId,
                        charged,
                        authorized,
                    )
                    return@withPayments fail(
                        ctx,
                        402,
                        "Charged amount does not match the authorized amount; refusing to buy",
                    )
                }
            }

            // Atomic idempotency claim: exactly one caller may proceed to buy.
            if (!store.claimLabelPurchase(sessionId)) {
                val fresh = store.getPaymentSession(sessionId)
                if (fresh?.labelUrl != null) {
                    ctx.json(labelResponse(fresh))
                    return@withPayments
                }
                return@withPayments fail(
                    ctx,
                    409,
                    "Label purchase already in progress; retry shortly",
                )
            }

            val bought =
                try {
                    service.buyLabel(
                        shipmentId =
                            session.shipmentId
                                ?: throw IllegalStateException("Session has no shipment_id"),
                        originalRateId = session.rateId,
                        endShipperId = session.endShipperId ?: store.getEndShipperId(),
                        maxBaseRate = session.paidBaseRate?.let { BigDecimal.valueOf(it) },
                    )
                } catch (e: Exception) {
                    // Release the claim so a legitimate retry can proceed.
                    store.releaseLabelPurchaseClaim(sessionId)
                    log.warn("Label purchase failed for {}: {}", sessionId, e.message)
                    // Return a fixed, generic message — the upstream detail (which can
                    // reveal the merchant's cost basis, e.g. "Rate increased since
                    // payment (7.50 > 7.36)", or EasyPost account internals) is logged
                    // above but never surfaced to the client.
                    return@withPayments fail(
                        ctx,
                        502,
                        "Label purchase failed; please retry",
                    )
                }

            session.labelUrl = bought.labelUrl
            session.qrCodeUrl = bought.qrCodeUrl
            session.trackingCode = bought.trackingCode
            store.savePaymentSession(session)

            bought.labelUrl?.let { url ->
                val markup = store.getMarkupConfig()
                store.saveLabel(
                    LabelRecord(
                        id = UUID.randomUUID().toString(),
                        sessionId = session.sessionId,
                        labelUrl = url,
                        qrCodeUrl = bought.qrCodeUrl,
                        trackingCode = bought.trackingCode,
                        carrier = bought.carrier,
                        service = bought.service,
                        amount = session.amount,
                        baseRate = bought.baseRate,
                        percentageMarkup = markup.percentageMarkup,
                        fixedFeeCents = markup.fixedFeeCents,
                        shipmentId = session.shipmentId,
                        senderPhone = bought.senderPhone,
                    ),
                )
                emitLabelPurchased(ctx, session, bought, markup, rail = "card_3ds")
            }
            ctx.json(
                mapOf(
                    "label_url" to session.labelUrl,
                    "qr_code_url" to session.qrCodeUrl,
                    "tracking_code" to session.trackingCode,
                    "carrier" to bought.carrier,
                    "service" to bought.service,
                ),
            )
        }

    /**
     * Report a successful label purchase to the (optional) usage-event webhook.
     * Fire-and-forget: enqueues on a background worker and can never block or
     * fail the purchase — even event *construction* errors are swallowed here.
     */
    private fun emitLabelPurchased(
        ctx: Context,
        session: PaymentSession,
        bought: BoughtLabel,
        markup: MarkupConfig,
        rail: String,
    ) {
        if (!events.enabled) return
        try {
            events.emitLabelPurchased(
                LabelPurchasedEvent(
                    tenantKey = ctx.attribute(API_KEY_PREFIX_ATTR),
                    sessionId = session.sessionId,
                    carrier = bought.carrier,
                    service = bought.service,
                    carrierCostCents =
                        bought.baseRate?.let { LabelPurchasedEvent.dollarsToCents(it) },
                    markupPct = markup.percentageMarkup,
                    fixedFeeCents = markup.fixedFeeCents,
                    buyerChargeCents = LabelPurchasedEvent.dollarsToCents(session.amount),
                    currency = session.currency,
                    easyPostShipmentId = session.shipmentId,
                    paymentTxnId = session.externalId,
                    paymentRail = rail,
                ),
            )
        } catch (e: Exception) {
            log.debug("Usage event not emitted: {}", e.message)
        }
    }

    private fun labelResponse(session: PaymentSession): Map<String, Any?> {
        val label = store.getLabelBySession(session.sessionId)
        return mapOf(
            "label_url" to session.labelUrl,
            "qr_code_url" to session.qrCodeUrl,
            "tracking_code" to session.trackingCode,
            "carrier" to label?.carrier,
            "service" to label?.service,
        )
    }

    // ---- Frictionless / card-on-file (account-gated; SPEC_R3 §5) -------------

    /**
     * Save a card on file (Maverick customer vault) for one-tap repeat checkout.
     * **Server-side and account-gated**: reachable only with a **secret** key
     * (never a publishable/browser key — see [isPublishableSafe]) and only when the
     * deployment's tier armed [ShipKitConfig.frictionlessAllowed]. A self-host / BYO
     * deployment is refused with `403` here (and again in the client, defence in
     * depth). Card data never reaches ShipKit: the body carries a Maverick Hosted
     * Fields **card token**, not a PAN. Emits `{success, vault_id, card_token}`.
     */
    fun saveCardOnFile(ctx: Context) =
        withPayments(ctx) { client ->
            if (!requireFrictionless(ctx)) return@withPayments
            val body = ctx.bodyMap()
            val cardToken =
                (body["card_token"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@withPayments fail(ctx, 400, "card_token is required")

            @Suppress("UNCHECKED_CAST")
            val billing = body["billing"] as? Map<String, Any?>
            val saved =
                try {
                    client.saveCard(cardToken, billing)
                } catch (e: IOException) {
                    log.warn("Save-card failed: {}", e.message)
                    return@withPayments fail(ctx, 502, "Could not save the card; please retry")
                }
            ctx.json(
                mapOf(
                    "success" to true,
                    "vault_id" to saved.vaultId,
                    "card_token" to saved.cardToken,
                ),
            )
        }

    /**
     * One-tap purchase on a **saved card**: price the rate server-side, charge the
     * saved card **frictionlessly** (`3ds:false`), and buy the label — the
     * account-gated repeat-checkout path. Like [saveCardOnFile] it is secret-key +
     * [ShipKitConfig.frictionlessAllowed] gated.
     *
     * The charge amount is computed on the server from `shipment_id` + `rate_id` +
     * markup (a client-sent amount is ignored). **Idempotent** on a required
     * `idempotency_key`: the charge and the label are taken at most once, and the
     * card is charged before the label is bought — a buy that fails after a
     * successful charge does NOT re-charge on retry (the recorded `approved` session
     * short-circuits the charge, only the label buy is re-attempted).
     *
     * The charge carries a **deterministic externalId** (the session id, keyed off
     * the idempotency key) registered on the gateway before the money call, so a
     * charge whose HTTP response is lost (a network timeout after the gateway
     * charged) is reconciled — not re-charged: the handler looks the charge up by
     * externalId ([LiftedPaymentsClient.verifyFrictionlessCharge]) both before
     * charging and after a charge IOException, and adopts an already-approved
     * charge instead of charging the card twice. This mirrors the 3-D Secure
     * hosted-form path, which reconciles by externalId via `verifyPayment`.
     * Emits `{label_url, qr_code_url, tracking_code, carrier, service, transaction_id, amount}`.
     */
    fun chargeSavedCard(ctx: Context) =
        withPayments(ctx) { client ->
            if (!requireFrictionless(ctx)) return@withPayments
            val service =
                easyPost
                    ?: return@withPayments fail(
                        ctx,
                        503,
                        "Shipping is not configured (set EASYPOST_API_KEY)",
                    )
            val body = ctx.bodyMap()
            val vaultId =
                (body["vault_id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@withPayments fail(ctx, 400, "vault_id is required")
            val shipmentId =
                (body["shipment_id"] as? String)?.takeIf { it.isNotBlank() }
                    ?: return@withPayments fail(ctx, 400, "shipment_id is required")
            val rateId =
                (body["rate_id"] as? String)?.takeIf { it.isNotBlank() }
                    ?: return@withPayments fail(ctx, 400, "rate_id is required")
            // A caller-supplied idempotency key makes the charge + buy at-most-once.
            val idempotencyKey =
                (body["idempotency_key"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@withPayments fail(ctx, 400, "idempotency_key is required")

            @Suppress("UNCHECKED_CAST")
            val billing = body["billing"] as? Map<String, Any?>
            val sessionId = "saved-$idempotencyKey"

            // Idempotent fast path: already bought → return the same label.
            store.getPaymentSession(sessionId)?.let { existing ->
                if (existing.labelUrl != null) {
                    ctx.json(labelResponse(existing))
                    return@withPayments
                }
            }

            // Authoritative amount: rate + markup + tier surcharge; never the client's.
            val quote =
                try {
                    service.priceRate(shipmentId, rateId, store.getMarkupConfig())
                } catch (e: IllegalArgumentException) {
                    return@withPayments fail(ctx, 400, e.message ?: "Invalid rate_id")
                }
            if (!quote.currency.equals("USD", ignoreCase = true)) {
                return@withPayments fail(
                    ctx,
                    400,
                    "Only USD rates can be charged (got ${quote.currency})",
                )
            }
            val amount = config.surcharge.applyTo(BigDecimal(quote.amount))

            // Serialize per idempotency key: exactly one caller charges + buys.
            if (!store.claimLabelPurchase(sessionId)) {
                val fresh = store.getPaymentSession(sessionId)
                if (fresh?.labelUrl != null) {
                    ctx.json(labelResponse(fresh))
                    return@withPayments
                }
                return@withPayments fail(
                    ctx,
                    409,
                    "A saved-card purchase is already in progress; retry shortly",
                )
            }

            // Charge only if a prior attempt has not already done so. A recorded
            // `approved` session means the card was charged but the label buy failed
            // — retry the buy WITHOUT charging again.
            val priorCharge = store.getPaymentSession(sessionId)
            if (priorCharge?.status != "approved") {
                // Deterministic idempotency key registered on the gateway before the
                // charge, so a lost-response charge can be reconciled (not
                // re-charged) by externalId — see verifyFrictionlessCharge.
                val externalId = sessionId

                // (1) Reconcile BEFORE charging. A previous request whose HTTP
                // response was lost may already have charged this card; if the
                // gateway shows an approved charge for this externalId, adopt it and
                // never charge a second time. A lookup error falls through to the
                // charge, whose own lost-response recovery (2) still guards a double.
                val existing =
                    try {
                        client.verifyFrictionlessCharge(externalId)
                    } catch (e: IOException) {
                        log.warn(
                            "Saved-card pre-charge reconcile failed for {}: {}",
                            sessionId,
                            e.message,
                        )
                        null
                    }

                val result =
                    if (existing != null && existing.approved) {
                        existing
                    } else {
                        try {
                            client.chargeSavedCard(
                                amount,
                                vaultId,
                                billing,
                                externalId = externalId,
                            )
                        } catch (e: IOException) {
                            // (2) The gateway MAY have charged the card before the
                            // response was lost. Reconcile by the pre-registered
                            // externalId BEFORE giving up; adopt an already-approved
                            // charge so a client retry does not re-charge the card.
                            val recovered =
                                runCatching { client.verifyFrictionlessCharge(externalId) }
                                    .getOrNull()
                            if (recovered == null || !recovered.approved) {
                                store.releaseLabelPurchaseClaim(sessionId)
                                log.warn(
                                    "Saved-card charge failed for {}: {}",
                                    sessionId,
                                    e.message,
                                )
                                return@withPayments fail(
                                    ctx,
                                    502,
                                    "Could not charge the saved card; please retry",
                                )
                            }
                            log.warn(
                                "Saved-card charge response lost for {}; adopted the prior " +
                                    "charge via externalId reconciliation (no re-charge)",
                                sessionId,
                            )
                            recovered
                        }
                    }
                if (!result.approved) {
                    store.releaseLabelPurchaseClaim(sessionId)
                    return@withPayments fail(
                        ctx,
                        402,
                        "Saved-card charge not approved (status=${result.status})",
                    )
                }
                store.savePaymentSession(
                    PaymentSession(
                        sessionId = sessionId,
                        amount = amount.toDouble(),
                        description =
                            body["description"] as? String ?: "Shipping Label Purchase (saved card)",
                        externalId = result.transactionId.ifBlank { externalId },
                        createdAt = System.currentTimeMillis(),
                        status = "approved",
                        shipmentId = shipmentId,
                        rateId = rateId,
                        paidBaseRate = quote.baseRate.toDouble(),
                        currency = "USD",
                        endShipperId = body["end_shipper_id"] as? String,
                    ),
                )
            }

            val session = store.getPaymentSession(sessionId)
            val bought =
                try {
                    service.buyLabel(
                        shipmentId = shipmentId,
                        originalRateId = rateId,
                        endShipperId = session?.endShipperId ?: store.getEndShipperId(),
                        maxBaseRate = quote.baseRate,
                    )
                } catch (e: Exception) {
                    // The card is already charged; release the claim so a retry can
                    // complete the buy (the recorded session skips the re-charge).
                    store.releaseLabelPurchaseClaim(sessionId)
                    log.warn("Saved-card label buy failed for {}: {}", sessionId, e.message)
                    // Return a fixed, generic message — the upstream detail (which can
                    // reveal the merchant's cost basis, e.g. "Rate increased since
                    // payment (7.50 > 7.36)", or EasyPost account internals) is logged
                    // above but never surfaced to the client.
                    return@withPayments fail(
                        ctx,
                        502,
                        "Label purchase failed; please retry",
                    )
                }

            if (session != null) {
                session.labelUrl = bought.labelUrl
                session.qrCodeUrl = bought.qrCodeUrl
                session.trackingCode = bought.trackingCode
                store.savePaymentSession(session)
                bought.labelUrl?.let { url ->
                    val markup = store.getMarkupConfig()
                    store.saveLabel(
                        LabelRecord(
                            id = UUID.randomUUID().toString(),
                            sessionId = session.sessionId,
                            labelUrl = url,
                            qrCodeUrl = bought.qrCodeUrl,
                            trackingCode = bought.trackingCode,
                            carrier = bought.carrier,
                            service = bought.service,
                            amount = session.amount,
                            baseRate = bought.baseRate,
                            percentageMarkup = markup.percentageMarkup,
                            fixedFeeCents = markup.fixedFeeCents,
                            shipmentId = shipmentId,
                            senderPhone = bought.senderPhone,
                        ),
                    )
                    emitLabelPurchased(ctx, session, bought, markup, rail = "card_saved")
                }
            }
            ctx.json(
                mapOf(
                    "label_url" to bought.labelUrl,
                    "qr_code_url" to bought.qrCodeUrl,
                    "tracking_code" to bought.trackingCode,
                    "carrier" to bought.carrier,
                    "service" to bought.service,
                    "transaction_id" to (session?.externalId ?: ""),
                    "amount" to amount.toPlainString(),
                ),
            )
        }

    /**
     * Gate the frictionless money paths. Writes a `403` and returns `false` unless
     * [ShipKitConfig.frictionlessAllowed] — the account/tier capability — is armed.
     * Forced 3-D Secure is the only mode for self-host / BYO, so those deployments
     * are refused here.
     */
    private fun requireFrictionless(ctx: Context): Boolean {
        if (!config.frictionlessAllowed) {
            fail(
                ctx,
                403,
                "Frictionless mode (3-D Secure off / card-on-file) is not enabled for this " +
                    "account. Forced 3-D Secure is the only mode for self-host / " +
                    "bring-your-own-payments. Frictionless is available on a Lifted " +
                    "merchant/managed account or enterprise custom-dev (support@liftedholdings.com).",
            )
            return false
        }
        return true
    }

    // ---- Tier + pricing model ------------------------------------------------

    /**
     * Report the deployment's adoption tier and its pricing knobs — the honest
     * three-tier story surfaced to the widget/demo:
     *
     *  - `tier` — `selfhost` | `merchant` | `managed` (informational only).
     *  - `surcharge` — the tier-2 buyer surcharge (3.75% + $0.15) and whether it
     *    is passed to the buyer.
     *  - `shipping_markup` — the tier-3 markup Lifted earns on managed shipping.
     *  - `payments` — the gateway environment + browser card-entry model.
     *
     * Non-secret marketing/config data, so it is reachable by publishable keys.
     * Apply for a merchant/managed account: https://liftedholdings.com/payments
     */
    fun getTierConfig(ctx: Context) {
        val markup = store.getMarkupConfig()
        ctx.json(
            mapOf(
                "tier" to config.tier.slug,
                "label" to config.tier.label,
                "surcharge" to
                    mapOf(
                        "enabled" to config.surcharge.enabled,
                        "percentage" to config.surcharge.percentage.toPlainString(),
                        "fixed_cents" to config.surcharge.fixedCents,
                        "monthly_fee_usd" to MERCHANT_MONTHLY_FEE_USD,
                    ),
                "shipping_markup" to
                    mapOf(
                        "percentage_markup" to markup.percentageMarkup,
                        "fixed_fee_cents" to markup.fixedFeeCents,
                    ),
                "payments" to
                    mapOf(
                        "configured" to config.paymentsEnabled,
                        "environment" to (
                            config.payments
                                ?.environment
                                ?.name
                                ?.lowercase()
                        ),
                        "card_entry" to (
                            config.payments
                                ?.cardEntryMode
                                ?.name
                                ?.lowercase()
                        ),
                    ),
                // The account-gated frictionless capability (SPEC_R3 §5). `allowed`
                // (and `save_cards`, gated by the same capability) is FALSE by default
                // and always false for self-host / BYO — forced 3-D Secure is their
                // only mode. This is server-derived; it is never a client toggle.
                "frictionless" to
                    mapOf(
                        "allowed" to config.frictionlessAllowed,
                        "save_cards" to config.frictionlessAllowed,
                    ),
            ),
        )
    }

    // ---- Markup configuration ------------------------------------------------

    fun getMarkupConfig(ctx: Context) {
        val config = store.getMarkupConfig()
        ctx.json(
            mapOf(
                "percentage_markup" to config.percentageMarkup,
                "fixed_fee_cents" to config.fixedFeeCents,
                "fixed_fee_dollars" to config.fixedFeeCents / 100.0,
            ),
        )
    }

    /**
     * Update the shipping markup. Two accepted body shapes:
     *
     *  - **Native**: `{percentage_markup, fixed_fee_cents}` — the shape
     *    `GET /api/config/markup` reports.
     *  - **Managed**: `{markup_pct, fixed_fee, card_fee_pct?}` — percent +
     *    **dollars**, the shape a hosting control plane typically holds. Bounds:
     *    `markup_pct` 0–100, `fixed_fee` $0–$1000. The optional `card_fee_pct`
     *    (0–100) is validated and echoed for forward compatibility but not
     *    persisted — the buyer card surcharge is a fixed, env-driven toggle
     *    (`SHIPKIT_SURCHARGE_ENABLED`), not a stored setting.
     *
     * Both shapes land in the same [MarkupConfig] store write; auth is a secret
     * `sk_` key or (when configured) the managed bearer token.
     */
    fun updateMarkupConfig(ctx: Context) {
        val body = ctx.bodyMap()
        val managedShape = "markup_pct" in body || "fixed_fee" in body
        val nativeShape = "percentage_markup" in body || "fixed_fee_cents" in body
        // A body mixing both shapes is ambiguous for a pricing write — refuse it
        // rather than silently preferring one set of numbers over the other.
        if (managedShape && nativeShape) {
            fail(
                ctx,
                400,
                "Send either {markup_pct, fixed_fee} or " +
                    "{percentage_markup, fixed_fee_cents}, not a mix of both",
            )
            return
        }
        val cardFeePct = (body["card_fee_pct"] as? Number)?.toDouble()
        if (cardFeePct != null &&
            (!cardFeePct.isFinite() || cardFeePct < 0.0 || cardFeePct > MANAGED_MAX_MARKUP_PCT)
        ) {
            fail(ctx, 400, "card_fee_pct must be between 0 and ${MANAGED_MAX_MARKUP_PCT.toInt()}")
            return
        }
        val markup =
            if (managedShape) {
                parseManagedMarkup(ctx, body) ?: return
            } else {
                val percentage = (body["percentage_markup"] as? Number)?.toDouble()
                val fixedFeeCents = (body["fixed_fee_cents"] as? Number)?.toInt()
                if (percentage == null || fixedFeeCents == null) {
                    ctx.status(400).json(
                        error("percentage_markup and fixed_fee_cents are required"),
                    )
                    return
                }
                percentage to fixedFeeCents
            }
        try {
            store.updateMarkupConfig(MarkupConfig(markup.first, markup.second))
            val response =
                mutableMapOf<String, Any?>(
                    "success" to true,
                    "percentage_markup" to markup.first,
                    "fixed_fee_cents" to markup.second,
                )
            if (cardFeePct != null) response["card_fee_pct"] = cardFeePct
            ctx.json(response)
        } catch (e: IllegalArgumentException) {
            ctx.status(400).json(error(e.message ?: "Invalid markup"))
        }
    }

    /**
     * Parse + validate the managed `{markup_pct, fixed_fee}` shape into
     * `(percentageMarkup, fixedFeeCents)`. Writes a `400` and returns `null` on
     * any invalid field. (`card_fee_pct` is validated by the caller for both
     * body shapes.)
     */
    private fun parseManagedMarkup(
        ctx: Context,
        body: Map<String, Any?>,
    ): Pair<Double, Int>? {
        val markupPct = (body["markup_pct"] as? Number)?.toDouble()
        val fixedFeeDollars = (body["fixed_fee"] as? Number)?.toDouble()
        if (markupPct == null || fixedFeeDollars == null) {
            fail(ctx, 400, "markup_pct and fixed_fee are required")
            return null
        }
        if (!markupPct.isFinite() || markupPct < 0.0 || markupPct > MANAGED_MAX_MARKUP_PCT) {
            fail(ctx, 400, "markup_pct must be between 0 and ${MANAGED_MAX_MARKUP_PCT.toInt()}")
            return null
        }
        val maxFixedDollars = MarkupConfig.MAX_FIXED_FEE_CENTS / 100
        if (!fixedFeeDollars.isFinite() || fixedFeeDollars < 0.0 ||
            fixedFeeDollars > maxFixedDollars
        ) {
            fail(ctx, 400, "fixed_fee must be between 0 and $maxFixedDollars dollars")
            return null
        }
        val fixedFeeCents =
            BigDecimal
                .valueOf(fixedFeeDollars)
                .movePointRight(2)
                .setScale(0, RoundingMode.HALF_UP)
                .intValueExact()
        return markupPct to fixedFeeCents
    }

    // ---- Labels --------------------------------------------------------------

    fun getLabel(ctx: Context) = respondLabel(ctx, store.getLabel(ctx.pathParam("labelId")))

    fun getLabelBySession(ctx: Context) =
        respondLabel(ctx, store.getLabelBySession(ctx.pathParam("sessionId")))

    fun shredLabel(ctx: Context) {
        if (store.deleteLabelBySession(ctx.pathParam("sessionId"))) {
            ctx.json(
                mapOf(
                    "success" to true,
                    "message" to
                        "Label removed from storage. This does not void the label with the carrier.",
                ),
            )
        } else {
            ctx.status(404).json(error("Label not found or already expired"))
        }
    }

    fun cleanupExpired(ctx: Context) {
        ctx.json(
            mapOf(
                "success" to true,
                "deletedLabels" to store.cleanupExpiredLabels(),
                "deletedSessions" to store.cleanupExpiredPaymentSessions(),
                "deletedVerifications" to store.cleanupExpiredVerificationSessions(),
            ),
        )
    }

    // ---- Admin + purchase history (gated by SMS verification) ----------------

    fun startVerification(ctx: Context) =
        withSms(ctx) {
            val body = ctx.bodyMap()
            val phone =
                (body["phone"] as? String)?.takeIf { it.isNotBlank() }
                    ?: return@withSms fail(ctx, 400, "phone is required")
            val isAdmin = body["admin"] as? Boolean ?: false

            if (isAdmin && !isAdminPhone(phone)) {
                log.warn("Rejected admin verification for phone ending in {}", maskPhone(phone))
                return@withSms fail(
                    ctx,
                    403,
                    "This phone number is not authorized for admin access",
                )
            }
            if (sms.start(phone)) {
                ctx.json(
                    mapOf(
                        "success" to true,
                        "sessionId" to store.createVerificationSession(phone),
                        "message" to "Verification code sent",
                    ),
                )
            } else {
                ctx.status(502).json(error("Failed to send verification code"))
            }
        }

    fun checkVerification(ctx: Context) =
        withSms(ctx) {
            val body = ctx.bodyMap()
            val sessionId = body["sessionId"] as? String
            val phone = body["phone"] as? String
            val code = body["code"] as? String
            if (sessionId.isNullOrBlank() || phone.isNullOrBlank() || code.isNullOrBlank()) {
                return@withSms fail(ctx, 400, "sessionId, phone, and code are required")
            }
            // The OTP is checked for `phone`, and the session is promoted to
            // verified ONLY if it was started for that same phone (store enforces
            // the phone binding). This closes the cross-phone bypass where an
            // attacker verifies an admin-phone session with an OTP for their own
            // number.
            if (sms.check(phone, code) &&
                store.markVerificationSessionVerified(sessionId, phone)
            ) {
                ctx.json(mapOf("success" to true, "verified" to true, "sessionId" to sessionId))
            } else {
                ctx.status(400).json(
                    mapOf(
                        "success" to false,
                        "verified" to false,
                        "error" to "Invalid verification code",
                    ),
                )
            }
        }

    fun getLabelHistory(ctx: Context) {
        val session = verifiedSession(ctx) ?: return
        ctx.json(
            mapOf(
                "success" to true,
                "labels" to store.getLabelsByPhone(session.phoneNumber).map { it.toMap() },
                "phoneNumber" to session.phoneNumber,
            ),
        )
    }

    fun getAllLabels(ctx: Context) {
        val session = verifiedSession(ctx) ?: return
        if (!isAdminPhone(session.phoneNumber)) {
            ctx.status(403).json(error("This phone number is not authorized for admin access"))
            return
        }
        val labels = store.getAllLabels()
        ctx.json(
            mapOf(
                "success" to true,
                "count" to labels.size,
                "labels" to labels.map { it.toMap(includeProfit = true) },
            ),
        )
    }

    // ---- API-key management (admin-gated) ------------------------------------

    /**
     * Mint a new API key. **Admin-gated** (a verified admin session — see
     * [requireAdmin]) on top of the API-key requirement the `before` filter
     * already enforces. The full key is returned **once** in `api_key`; only its
     * hash + metadata are stored. Body: `{label, mode?, scope?}` where `mode` is
     * `"live"` (default) or `"test"`, and `scope` is `"secret"` (default; full
     * server key) or `"publishable"` (browser widget key limited to the customer
     * rating + payment flow). Emits `201`.
     */
    fun createApiKey(ctx: Context) {
        if (!requireAdmin(ctx)) return
        val body = ctx.bodyMap()
        val label =
            (body["label"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return fail(ctx, 400, "label is required")
        val mode = KeyGenerator.Mode.fromString(body["mode"] as? String)
        val scope = KeyGenerator.Scope.fromString(body["scope"] as? String)
        mintKeyAndRespond(ctx, label, mode, scope)
    }

    /** List all API keys (metadata only; never the key or its hash). Admin-gated. */
    fun listApiKeys(ctx: Context) {
        if (!requireAdmin(ctx)) return
        respondKeyList(ctx)
    }

    /** Revoke an API key by id. Idempotent; `404` if unknown. Admin-gated. */
    fun revokeApiKey(ctx: Context) {
        if (!requireAdmin(ctx)) return
        revokeKeyAndRespond(ctx)
    }

    // ---- Managed key provisioning (control-plane bearer) ---------------------

    /**
     * Mint a new API key on behalf of the hosting control plane. Authenticated
     * **exclusively** by the managed bearer token — the same
     * `SHIPKIT_MANAGED_CONFIG_TOKEN` scheme as the managed markup write
     * ([managedConfigTokenAccepted]): constant-time compare, and when the
     * variable is unset the endpoint is disabled (fail closed) — even a valid
     * secret API key is refused, so the admin-gated `/api/keys` surface remains
     * the only in-band way for a key holder to mint keys.
     *
     * Body: `{label (required, ≤ 120 chars), scope: "pk"|"sk" (default "sk"),
     * mode: "live"|"test" (default "live")}`. Emits [createApiKey]'s `201`
     * response shape: the record's public map plus the one-time `api_key`
     * plaintext.
     */
    fun managedCreateApiKey(ctx: Context) {
        if (!requireManagedBearer(ctx)) return
        val body = ctx.bodyMap()
        val label =
            (body["label"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return fail(ctx, 400, "label is required")
        if (label.length > MANAGED_KEY_LABEL_MAX) {
            return fail(ctx, 400, "label must be at most $MANAGED_KEY_LABEL_MAX characters")
        }
        val scope =
            parseManagedScope(body["scope"])
                ?: return fail(ctx, 400, "scope must be \"pk\" or \"sk\"")
        val mode =
            parseManagedMode(body["mode"])
                ?: return fail(ctx, 400, "mode must be \"live\" or \"test\"")
        mintKeyAndRespond(ctx, label, mode, scope)
    }

    /**
     * List key records for control-plane reconciliation. Managed-bearer-only,
     * like [managedCreateApiKey]. Public maps only — never a plaintext key or a
     * stored hash.
     */
    fun managedListApiKeys(ctx: Context) {
        if (!requireManagedBearer(ctx)) return
        respondKeyList(ctx)
    }

    /**
     * Revoke a key by id for the control plane. Managed-bearer-only, like
     * [managedCreateApiKey]. Same idempotent semantics as [revokeApiKey]:
     * `404` for an unknown id; `200` otherwise, with `already_revoked: true`
     * when the key had been revoked before this call.
     */
    fun managedRevokeApiKey(ctx: Context) {
        if (!requireManagedBearer(ctx)) return
        revokeKeyAndRespond(ctx)
    }

    /**
     * Gate for the managed `/api/config/keys` surface: the request must carry
     * the managed bearer token. The `/api` before-filter already admits the
     * bearer on these routes; this second check refuses callers that arrived
     * with an ordinary API key instead, and (with the env unset) disables the
     * surface entirely. Writes the `401` itself; returns `false` when refused.
     */
    private fun requireManagedBearer(ctx: Context): Boolean {
        if (managedConfigTokenAccepted(ctx)) return true
        fail(
            ctx,
            401,
            "This endpoint is reserved for the hosting control plane: authenticate with " +
                "'Authorization: Bearer <token>' matching SHIPKIT_MANAGED_CONFIG_TOKEN. " +
                "It is disabled when that variable is unset.",
        )
        return false
    }

    /**
     * Strict scope parser for the managed surface: absent → [KeyGenerator.Scope.SECRET];
     * `"sk"`/`"secret"` → SECRET; `"pk"`/`"publishable"` → PUBLISHABLE; anything
     * else → `null` (rejected with `400`, unlike [KeyGenerator.Scope.fromString]'s
     * lenient default, so a control-plane typo cannot silently mint the wrong scope).
     */
    private fun parseManagedScope(raw: Any?): KeyGenerator.Scope? =
        when {
            raw == null -> {
                KeyGenerator.Scope.SECRET
            }

            raw !is String -> {
                null
            }

            else -> {
                when (raw.trim().lowercase()) {
                    "", "sk", "secret" -> KeyGenerator.Scope.SECRET
                    "pk", "publishable" -> KeyGenerator.Scope.PUBLISHABLE
                    else -> null
                }
            }
        }

    /** Strict mode parser: absent → LIVE; `"live"`/`"test"` only; else `null` → `400`. */
    private fun parseManagedMode(raw: Any?): KeyGenerator.Mode? =
        when {
            raw == null -> {
                KeyGenerator.Mode.LIVE
            }

            raw !is String -> {
                null
            }

            else -> {
                when (raw.trim().lowercase()) {
                    "", "live" -> KeyGenerator.Mode.LIVE
                    "test" -> KeyGenerator.Mode.TEST
                    else -> null
                }
            }
        }

    /** Shared mint + `201` response for [createApiKey] and [managedCreateApiKey]. */
    private fun mintKeyAndRespond(
        ctx: Context,
        label: String,
        mode: KeyGenerator.Mode,
        scope: KeyGenerator.Scope,
    ) {
        val minted = KeyGenerator.mint(label, mode, scope)
        apiKeys.add(minted.record)
        // Log the id/prefix only — never the full key.
        log.info("Minted API key {} (prefix {})", minted.record.id, minted.record.prefix)

        ctx.status(201).json(
            minted.record.toPublicMap() +
                mapOf(
                    "mode" to mode.name.lowercase(),
                    // Shown ONCE; not retrievable afterwards.
                    "api_key" to minted.plaintext,
                    "message" to
                        "Store this key now — it is shown only once and cannot be retrieved again.",
                ),
        )
    }

    /** Shared key listing (public maps only) for both list surfaces. */
    private fun respondKeyList(ctx: Context) {
        val keys = apiKeys.listAll()
        ctx.json(mapOf("count" to keys.size, "keys" to keys.map { it.toPublicMap() }))
    }

    /** Shared idempotent revoke-by-`{id}` for both revoke surfaces. */
    private fun revokeKeyAndRespond(ctx: Context) {
        val id = ctx.pathParam("id")
        if (apiKeys.get(id) == null) {
            return fail(ctx, 404, "API key not found")
        }
        val revoked = apiKeys.revoke(id)
        ctx.json(
            mapOf(
                "success" to true,
                "id" to id,
                "revoked" to true,
                "already_revoked" to !revoked,
            ),
        )
    }

    /**
     * Admin gate for the key-management surface. Reuses ShipKit's existing admin
     * mechanism: a valid SMS-verified session (`X-Session-ID` header) whose
     * phone is in [ShipKitConfig.adminPhoneWhitelist]. When SMS verification is
     * disabled there is no runtime admin, so keys are managed with the
     * `shipkitKeygen` CLI instead. Writes the `401`/`403` response itself and
     * returns `false` when access is denied.
     */
    private fun requireAdmin(ctx: Context): Boolean {
        val session = verifiedSession(ctx) ?: return false
        if (!isAdminPhone(session.phoneNumber)) {
            fail(ctx, 403, "This session is not authorized for admin access")
            return false
        }
        return true
    }

    // ---- Helpers -------------------------------------------------------------

    private fun verifiedSession(ctx: Context): com.lifted.shipkit.model.VerificationSession? {
        // The admin/history session id is read from the `X-Session-ID` HEADER only —
        // never the query string. A session identifier in the URL leaks through
        // access logs, proxy logs, browser history, and the Referer header (OWASP
        // session-in-URL). The admin/widget caller can always send a header.
        val sessionId = ctx.header("X-Session-ID")
        if (sessionId.isNullOrBlank()) {
            ctx.status(401).json(error("Verification session required"))
            return null
        }
        val session = store.getValidVerificationSession(sessionId)
        if (session == null) ctx.status(401).json(error("Invalid or expired session"))
        return session
    }

    private fun isAdminPhone(phone: String) =
        config.adminPhoneWhitelist.contains(PhoneNumbers.normalize(phone))

    /**
     * True while a payment session is still inside its advertised charge window
     * (see [PAYMENT_WINDOW_MINUTES]); the same window is returned to the client as
     * `expires_at`. It gates a stale UNPAID session so it cannot be spent long
     * after the customer was told it expired — and only that. A session whose card
     * a fresh verification proves is charged is bought regardless of the window;
     * see [purchaseLabelForSessionEndpoint].
     */
    private fun isPaymentWindowOpen(session: PaymentSession): Boolean =
        System.currentTimeMillis() - session.createdAt <=
            PAYMENT_WINDOW_MINUTES * 60_000L

    private fun maskPhone(phone: String): String {
        val n = PhoneNumbers.normalize(phone)
        return if (n.length >= 4) "***${n.takeLast(4)}" else "****"
    }

    private fun respondLabel(
        ctx: Context,
        label: LabelRecord?,
    ) {
        if (label != null) {
            ctx.json(mapOf("success" to true, "label" to label.toMap()))
        } else {
            ctx.status(404).json(error("Label not found or expired"))
        }
    }

    private inline fun withShipping(
        ctx: Context,
        block: (EasyPostService) -> Unit,
    ) {
        val service =
            easyPost
                ?: return run {
                    ctx.status(503).json(error("Shipping is not configured (set EASYPOST_API_KEY)"))
                    Unit
                }
        runCarrier(ctx) { block(service) }
    }

    private inline fun withPayments(
        ctx: Context,
        block: (LiftedPaymentsClient) -> Unit,
    ) {
        val client =
            payments
                ?: return run {
                    ctx.status(503).json(
                        error(
                            "Lifted Payments 3-D Secure is not configured. " +
                                "Get a merchant account at https://liftedholdings.com/payments",
                        ),
                    )
                    Unit
                }
        block(client)
    }

    private inline fun withSms(
        ctx: Context,
        block: () -> Unit,
    ) {
        if (!sms.enabled) {
            ctx.status(503).json(
                error(
                    "SMS verification is disabled (set SHIPKIT_SMS_ENABLED=true and Twilio credentials)",
                ),
            )
            return
        }
        block()
    }

    private inline fun runCarrier(
        ctx: Context,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: EasyPostException) {
            ctx.status(400).json(error(e.message ?: "Carrier request failed"))
        } catch (e: IllegalArgumentException) {
            ctx.status(400).json(error(e.message ?: "Invalid request"))
        } catch (e: IllegalStateException) {
            ctx.status(400).json(error(e.message ?: "Invalid request"))
        } catch (e: Exception) {
            log.warn("Unexpected error handling carrier request: {}", e.message)
            ctx.status(500).json(error("Unexpected error"))
        }
    }

    private fun error(message: String) = mapOf("success" to false, "error" to message)

    /** Write a JSON error response with [code]; returns Unit so it can follow `?:`. */
    private fun fail(
        ctx: Context,
        code: Int,
        message: String,
    ) {
        ctx.status(code).json(error(message))
    }

    private fun Context.bodyMap(): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return bodyAsClass(Map::class.java) as Map<String, Any?>
    }

    private fun LabelRecord.toMap(includeProfit: Boolean = false): Map<String, Any?> {
        val base =
            mapOf(
                "id" to id,
                "sessionId" to sessionId,
                "labelUrl" to labelUrl,
                "qrCodeUrl" to qrCodeUrl,
                "trackingCode" to trackingCode,
                "carrier" to carrier,
                "service" to service,
                "amount" to amount,
                "createdAt" to createdAt,
                "expiresAt" to expiresAt,
            )
        if (!includeProfit) return base
        return base +
            mapOf(
                "baseRate" to baseRate,
                "percentageMarkup" to percentageMarkup,
                "fixedFeeCents" to fixedFeeCents,
                "senderPhone" to senderPhone,
                "shipmentId" to shipmentId,
                "profit" to profit,
            )
    }

    /** snake_case tracking view for the `/api/tracking` read endpoint. */
    private fun TrackingRecord.toMap(): Map<String, Any?> =
        mapOf(
            "tracking_code" to trackingCode,
            "status" to status,
            "status_detail" to statusDetail,
            "carrier" to carrier,
            "est_delivery_date" to estDeliveryDate,
            "shipment_id" to shipmentId,
            "event_at" to eventAt,
            "updated_at" to updatedAt,
        )

    private companion object {
        /** Statuses at which a payment session is considered finished. */
        private val TERMINAL_STATUSES = setOf("approved", "declined", "failed")

        /** Canonical header carrying the caller's `sk_live_…`/`sk_test_…` API key. */
        private const val API_KEY_HEADER = "ShipKit-Api-Key"

        /**
         * Request attribute holding the authenticated key's non-secret display
         * prefix (`pk_live_abc123`) — the tenant identity for usage events/logs.
         */
        private const val API_KEY_PREFIX_ATTR = "shipkit.api_key_prefix"

        /** `Authorization` scheme prefix for the managed config token. */
        private const val BEARER_PREFIX = "Bearer "

        /** Longest `label` accepted by the managed key-provisioning mint. */
        private const val MANAGED_KEY_LABEL_MAX = 120

        /**
         * Upper bound for the managed markup shape's percentage fields. Tighter
         * than [MarkupConfig.MAX_PERCENTAGE_MARKUP] because a control plane sets
         * these remotely — a >100% shipping markup there is a fat-finger, not a
         * pricing strategy.
         */
        private const val MANAGED_MAX_MARKUP_PCT = 100.0

        /**
         * The tier-2 Lifted 3-D Secure merchant-account monthly fee (USD),
         * surfaced by `/api/config/tier` alongside the per-transaction surcharge.
         * Pricing lives at https://liftedholdings.com/payments.
         */
        private const val MERCHANT_MONTHLY_FEE_USD = 25

        /**
         * How long a payment session stays chargeable/buyable. Advertised to the
         * client as `expires_at` AND enforced before a label is bought, so the two
         * can never disagree. (The session ROW is retained far longer for label
         * re-download; this is only the charge window.)
         */
        private const val PAYMENT_WINDOW_MINUTES = 30L

        /**
         * Lifetime requested for a Hosted Fields access token, in minutes. Aligned
         * to [PAYMENT_WINDOW_MINUTES] and capped at the gateway's own 30-minute
         * maximum.
         *
         * The token's clock starts at MINT and the window's at session creation, so
         * the token does outlive the window by the mint round-trip — and a submit
         * accepted at 29:50 can be approved by the issuer after 30:00. That is safe
         * only because [purchaseLabelForSessionEndpoint] stops applying the window
         * once a fresh verification proves an approved, liability-shifted charge.
         * Do not re-add a window check ahead of that gate.
         */
        private const val HOSTED_FIELDS_TOKEN_MINUTES = 30

        /**
         * `externalId` prefix marking a session opened on the Hosted Fields rail,
         * where the BROWSER supplies the charged amount. Carried in the existing
         * `external_id` column (no migration) and read back in
         * [purchaseLabelForSessionEndpoint], which makes gateway-amount
         * reconciliation MANDATORY for these sessions — on this rail it is the only
         * control binding the charge to the server-computed quote.
         *
         * It also still starts with `shipkit-`, so anything matching the original
         * prefix keeps matching.
         */
        private const val HOSTED_FIELDS_EXTERNAL_ID_PREFIX = "shipkit-hf-"

        /**
         * Canonical path of the Hosted Fields session mint (the opt-in card-entry
         * rail). Kept in one place so the publishable-key allowlist and the
         * rate-limit allowlist cannot drift apart; `App.kt` registers the same
         * literal, matching how every other route there is written.
         */
        private const val HOSTED_FIELDS_SESSION_PATH = "/api/payment/hosted-fields/session"

        /**
         * Route prefix of the 3-D Secure return leg, which the gateway drives via
         * the cardholder's browser and which therefore cannot be API-key gated.
         * Kept in one place so the auth exemption and the route registration in
         * `App.kt` (`/api/payment/return/{sessionId}`) cannot drift apart.
         */
        const val PAYMENT_RETURN_PREFIX = "/api/payment/return/"
    }
}

/**
 * Thrown by [Handlers.authenticateApiKey] when a request is not authorized:
 * [statusCode] is `401` (missing/invalid/revoked key) or `403` (a publishable key
 * on a secret-only endpoint). Mapped to a canonical `{success:false, error}` body
 * by [com.lifted.shipkit.buildApp].
 */
class ApiKeyRejected(
    val statusCode: Int,
    message: String,
) : RuntimeException(message)
