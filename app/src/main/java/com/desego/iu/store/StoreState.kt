package com.desego.iu.store

import android.content.Context
import androidx.compose.runtime.*
import com.desego.R
import com.desego.data.BackendClient
import com.desego.data.DemoUser
import com.desego.data.OfflineStore
import com.desego.data.StoreSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Local cache of server-owned data. A checkout is committed locally only after Laravel confirms it. */
class StoreState(private val context: Context, private val user: DemoUser?) {
    private val scope = user?.email?.lowercase() ?: "guest"
    private val database = OfflineStore(context)
    private val prefs = context.getSharedPreferences("DesegoLiveStore_${user?.email.orEmpty()}", Context.MODE_PRIVATE)
    private val initial = database.read(scope, "state") ?: runCatching { JSONObject(prefs.getString("state", "{}")!!) }.getOrDefault(JSONObject())
    var name by mutableStateOf(initial.optString("name", user?.name ?: "Invitado")); private set
    var phone by mutableStateOf(initial.optString("phone", "")); private set
    var documentType by mutableStateOf("DNI"); private set
    var documentNumber by mutableStateOf(""); private set
    var birthDate by mutableStateOf(""); private set
    var preferredContactChannel by mutableStateOf("web"); private set
    var commercialConsent by mutableStateOf(false); private set
    var privacyRequests by mutableStateOf(emptyList<PrivacyRequestItem>()); private set
    var cart by mutableStateOf(readCart(initial.optJSONObject("cart"))); private set
    var favorites by mutableStateOf(initial.optJSONArray("favorites").list { it.getInt(this) }.toSet()); private set
    var addresses by mutableStateOf(emptyList<DeliveryAddress>()); private set
    var orders by mutableStateOf(emptyList<DemoOrder>()); private set
    var reservations by mutableStateOf(emptyList<DemoReservation>()); private set
    var loyaltyPoints by mutableIntStateOf(0); private set
    var loyaltyTier by mutableStateOf("Bronce"); private set
    var nextTier by mutableStateOf<String?>("Plata"); private set
    var pointsToNext by mutableIntStateOf(100); private set
    var lifetimeEarned by mutableIntStateOf(0); private set
    var rewards by mutableStateOf(emptyList<LoyaltyReward>()); private set
    var redemptions by mutableStateOf(emptyList<LoyaltyRedemption>()); private set
    var transactions by mutableStateOf(emptyList<LoyaltyTransaction>()); private set
    var reviews by mutableStateOf(emptyList<CustomerReview>()); private set
    var paymentMethods by mutableStateOf(emptyList<AccountPaymentMethod>()); private set
    var supportTickets by mutableStateOf(emptyList<CustomerSupportTicket>()); private set
    var orderEmails by mutableStateOf(true); private set
    var promoEmails by mutableStateOf(true); private set
    var preferredPayment by mutableStateOf("Efectivo"); private set
    var emailVerified by mutableStateOf(false); private set
    var phoneVerified by mutableStateOf(false); private set
    var niubizAvailable by mutableStateOf(false); private set
    var stats by mutableStateOf(CustomerStats()); private set
    var notifications by mutableStateOf(initial.optBoolean("notifications", true)); private set
    var coupon by mutableStateOf(initial.optString("coupon", "")); private set
    var busy by mutableStateOf(false); private set
    var loading by mutableStateOf(true); private set
    var connectionError by mutableStateOf<String?>(null); private set
    var pendingChanges by mutableIntStateOf(database.pending(scope).size); private set
    var syncIssue by mutableStateOf<String?>(null); private set
    var sessionExpired by mutableStateOf(false); private set
    var lastSynced by mutableStateOf(database.read("public", "sync")?.optLong("time", 0) ?: 0); private set
    private var checkoutKey = initial.optString("checkoutKey").takeIf { it.isNotBlank() } ?: prefs.getString("checkoutKey", null) ?: UUID.randomUUID().toString()
    private var refreshing = false
    private var closed = false
    val count get() = cart.values.sum()
    init {
        BackendClient.configure(context)
        demoProducts.clear()
        runCatching { (database.read("public", "catalog") ?: prefs.getString("catalog", null)?.let(::JSONObject))?.let(::applyCatalog) }
        if (user != null) {
            runCatching { (database.read(scope, "account") ?: prefs.getString("account", null)?.let(::JSONObject))?.let { applyAccount(it); database.write(scope, "account", it) } }
            database.read("guest", "state")?.let { guest ->
                val guestCart = readCart(guest.optJSONObject("cart"))
                if (cart.isEmpty()) cart = guestCart
                guest.optJSONArray("favorites").list { it.getInt(this) }.forEach { id ->
                    favorites = favorites + id
                    queue("favorite:$id", "api/mobile/favorites/$id", "PUT", JSONObject().put("favorited", true))
                }
                database.clearScope("guest")
            }
        }
        database.pending(scope).filter { it.resource.startsWith("favorite:") }.forEach { mutation ->
            val id = mutation.resource.substringAfter(':').toInt()
            favorites = if (mutation.payload.optBoolean("favorited")) favorites + id else favorites - id
        }
        database.pending(scope).firstOrNull { it.resource == "profile" }?.let {
            name = it.payload.getString("name")
            phone = it.payload.optString("phone")
        }
        save()
        prefs.edit().clear().apply()
    }
    suspend fun refresh() {
        if (refreshing || closed) return
        refreshing = true
        loading = demoProducts.isEmpty()
        try {
            val snapshot = withContext(Dispatchers.IO) { StoreSync.refresh(context, user?.email?.lowercase()) }
            if (closed) return
            applyCatalog(snapshot.getJSONObject("catalog"))
            sessionExpired = user != null && snapshot.optJSONObject("user")?.optString("email")?.lowercase() != scope
            if (!sessionExpired) snapshot.optJSONObject("account")?.let(::applyAccount)
            val pending = database.pending(scope)
            pendingChanges = pending.size
            syncIssue = if (sessionExpired) "Tu sesión venció. Ingresa para sincronizar tus cambios." else pending.firstOrNull { it.error != null }?.error
            pending.filter { it.resource.startsWith("favorite:") }.forEach { mutation ->
                val id = mutation.resource.substringAfter(':').toInt()
                favorites = if (mutation.payload.optBoolean("favorited")) favorites + id else favorites - id
            }
            pending.firstOrNull { it.resource == "profile" }?.let { profile(it.payload.getString("name"), it.payload.optString("phone")) }
            connectionError = null
            lastSynced = System.currentTimeMillis()
            database.write("public", "sync", JSONObject().put("time", lastSynced))
            save()
        } catch (error: Exception) { connectionError = error.message ?: "No se pudo actualizar la carta." }
        finally { loading = false; refreshing = false }
    }
    suspend fun refreshAccount() {
        val result = withContext(Dispatchers.IO) { BackendClient.request("api/mobile/account") }
        applyAccount(result)
        database.write(scope, "account", result)
    }
    private fun applyCatalog(data: JSONObject) {
        storeDeliveryFeeCents.intValue = Math.round(data.optDouble("delivery_fee", 0.0) * 100).toInt().coerceAtLeast(0)
        if (user != null && data.has("favorite_ids")) {
            val serverFavs = data.optJSONArray("favorite_ids").list { it.getInt(this) }.toSet()
            val pendingFavResources = database.pending(scope).filter { it.resource.startsWith("favorite:") }
            favorites = serverFavs
            pendingFavResources.forEach { mutation ->
                val id = mutation.resource.substringAfter(':').toInt()
                favorites = if (mutation.payload.optBoolean("favorited")) favorites + id else favorites - id
            }
        }
        val products = data.getJSONArray("products").list { array ->
            val product = array.getJSONObject(this)
            val title = product.getString("name")
            val image = when {
                title.contains("arroz",true) -> R.drawable.food_arroz
                title.contains("chicha",true) -> R.drawable.food_chicha
                title.contains("chocolate",true) -> R.drawable.food_chocolate
                title.contains("frito",true) -> R.drawable.food_pescado
                else -> R.drawable.food_ceviche
            }
            val resolvedImageUrl = product.optString("image_url").takeUnless { it == "null" || it.isBlank() }
                ?: product.optString("image").takeUnless { it == "null" }.orEmpty()
            StoreProduct(product.getInt("id"), title, product.getString("category"),
                Math.round(product.getDouble("price")*100).toInt(),image,product.optString("description"),product.optString("allergens"),available=product.optBoolean("can_order", true), imageUrl=resolvedImageUrl)
        }
        demoProducts.clear(); demoProducts.addAll(products)
        cart = cart.filterKeys { id -> products.any { it.id == id } }
    }
    private fun applyAccount(data: JSONObject) {
        val loyaltyJson = data.optJSONObject("loyalty")
        loyaltyPoints = loyaltyJson?.optInt("points_balance", 0) ?: 0
        loyaltyJson?.let { loy ->
            loyaltyPoints = loy.optInt("points_balance", 0)
            lifetimeEarned = loy.optInt("lifetime_earned", 0)
            loyaltyTier = loy.optString("tier", "Bronce")
            nextTier = loy.optString("next_tier").takeUnless { it == "null" || it.isBlank() }
            pointsToNext = loy.optInt("points_to_next", loy.optInt("points_to_next_tier", 0))
        }
        data.optJSONObject("customer")?.let {
            name = it.optString("full_name", user?.name.orEmpty())
            phone = it.optString("phone", "").takeUnless { v -> v == "null" }.orEmpty()
            documentType = it.optString("document_type", "DNI").takeUnless { v -> v == "null" || v.isBlank() } ?: "DNI"
            documentNumber = it.optString("document_number", "").takeUnless { v -> v == "null" }.orEmpty()
            birthDate = it.optString("birth_date", "").takeUnless { v -> v == "null" }?.take(10).orEmpty()
            preferredContactChannel = it.optString("canal_contacto_preferido", "web").takeUnless { v -> v == "null" || v.isBlank() } ?: "web"
            emailVerified = !it.isNull("email_verified_at") && it.optString("email_verified_at").isNotBlank()
            phoneVerified = !it.isNull("phone_verified_at") && it.optString("phone_verified_at").isNotBlank()
        }
        (data.optJSONObject("orderStats") ?: data.optJSONObject("stats"))?.let {
            stats = CustomerStats(
                ordersCount = it.optInt("orders_count", 0),
                totalSpent = it.optDouble("total_spent", 0.0),
                activeReservationsCount = data.optInt("activeReservationsCount", it.optInt("active_reservations", 0))
            )
        }
        when {
            data.has("favorite_ids") -> favorites = data.optJSONArray("favorite_ids").list { it.getInt(this) }.toSet()
            data.has("favorites") -> favorites = data.optJSONArray("favorites").list { arr ->
                val item = arr.optJSONObject(this)
                item?.getInt("id") ?: arr.getInt(this)
            }.toSet()
        }
        addresses = data.optJSONArray("addresses").list { array ->
            val a = array.getJSONObject(this)
            val isDefault = a.optBoolean("is_default") || a.optInt("is_default", 0) == 1
            DeliveryAddress(a.getLong("id").toString(), a.optString("label", "Casa").ifBlank { "Casa" }, a.getString("address_line"), a.getString("district"),
                a.optString("reference").takeUnless { it == "null" }.orEmpty(), isDefault)
        }
        orders = data.optJSONArray("orders").list { array ->
            val o = array.getJSONObject(this); val lines = o.getJSONArray("items"); val items = mutableMapOf<Int, Int>(); val names = mutableMapOf<Int, String>(); val prices = mutableMapOf<Int, Int>()
            for (i in 0 until lines.length()) { val line = lines.getJSONObject(i); val id = line.getInt("product_id"); items[id] = line.getInt("quantity"); names[id] = line.getString("product_name"); prices[id] = Math.round(line.getDouble("unit_price")*100).toInt() }
            val delivery = o.optJSONObject("delivery")
            DemoOrder(o.optString("order_number"), localDate(o.getString("created_at")), items, Math.round(o.getDouble("total")*100).toInt(), o.getString("order_type"), delivery?.optString("address_line").orEmpty(), o.optString("payment_preference", "Al recibir"), o.optString("notes").takeUnless { it == "null" }.orEmpty(), o.getString("status"), o.getLong("id"), names, prices,
                paymentStatus = o.optString("payment_status", "Pendiente"), recipientPhone = delivery?.optString("recipient_phone").orEmpty(),
                deliveryDistrict = delivery?.optString("zone").orEmpty(), onlinePaymentPending = o.optBoolean("online_payment_pending"),
                onlinePaymentDeclined = o.optBoolean("online_payment_declined"), hasDiningSession = o.optBoolean("has_dining_session"))
        }
        reservations = data.optJSONArray("reservations").list { array ->
            val r = array.getJSONObject(this); val date = localDate(r.getString("reservation_at"))
            val tablesArr = r.optJSONArray("tables")
            val tablesText = tablesArr.list { arr -> arr.optJSONObject(this)?.optString("label") ?: arr.getString(this) }.joinToString(" + ")
            DemoReservation(
                id = r.getLong("id").toString(),
                date = date.substringBefore(' '),
                time = date.substringAfter(' ', ""),
                people = r.getInt("guest_count"),
                status = r.getString("status"),
                code = r.optString("reservation_code"),
                tablesLabel = tablesText
            )
        }
        val rewardsArr = data.optJSONArray("rewards") ?: loyaltyJson?.optJSONArray("rewards")
        rewards = rewardsArr.list { array ->
            val r = array.getJSONObject(this)
            LoyaltyReward(r.getInt("id"), r.optString("reward_code"), r.getString("name"),
                r.optString("description"), r.optString("reward_type"), r.getInt("points_cost"), r.optDouble("discount_amount", 0.0))
        }
        val redemptionsArr = data.optJSONArray("redemptions") ?: loyaltyJson?.optJSONArray("redemptions")
        redemptions = redemptionsArr.list { array ->
            val r = array.getJSONObject(this)
            LoyaltyRedemption(r.getInt("id"), r.getString("redemption_code"), r.getInt("points_spent"),
                r.getString("status"), r.getString("reward_name"), localDate(r.getString("issued_at")))
        }
        val transactionsArr = data.optJSONArray("transactions") ?: loyaltyJson?.optJSONArray("transactions")
        transactions = transactionsArr.list { array ->
            val t = array.getJSONObject(this)
            LoyaltyTransaction(t.getInt("id"), t.getString("transaction_type"), t.getInt("points_delta"),
                t.getInt("balance_after"), t.optString("description"), localDate(t.getString("created_at")))
        }
        reviews = data.optJSONArray("reviews").list { array ->
            val rev = array.getJSONObject(this)
            CustomerReview(rev.getInt("id"), rev.getInt("product_id"), rev.optString("product_name", "Plato"),
                rev.getInt("rating"), rev.optString("comment"), localDate(rev.getString("created_at")))
        }
        paymentMethods = data.optJSONArray("payment_methods").list { array ->
            val method = array.getJSONObject(this)
            AccountPaymentMethod(
                id = method.optString("id"), type = method.optString("type"), label = method.optString("label"),
                holderName = method.optString("holder_name").takeUnless { it == "null" }.orEmpty(),
                phone = method.optString("phone").takeUnless { it == "null" }.orEmpty(),
                brand = method.optString("brand").takeUnless { it == "null" }.orEmpty(),
                last4 = method.optString("last4").takeUnless { it == "null" }.orEmpty(),
                expiry = method.optString("expiry").takeUnless { it == "null" }.orEmpty(),
                notes = method.optString("notes").takeUnless { it == "null" }.orEmpty(),
                isDefault = method.optBoolean("is_default") || method.optInt("is_default", 0) == 1
            )
        }
        supportTickets = data.optJSONArray("tickets").list { array ->
            val ticket = array.getJSONObject(this)
            val messages = ticket.optJSONArray("messages") ?: JSONArray()
            CustomerSupportTicket(
                id = ticket.getLong("id"), number = ticket.optString("ticket_number"), subject = ticket.optString("subject"),
                category = ticket.optString("category"), priority = ticket.optString("priority"), status = ticket.optString("status"),
                messages = (0 until messages.length()).map { messageIndex ->
                    val item = messages.getJSONObject(messageIndex)
                    SupportTicketMessage(item.optString("author_name"), item.optString("message"), item.optBoolean("is_customer_message"))
                }
            )
        }
        data.optJSONArray("consentimientos")?.let { arr ->
            val latestCommercial = (0 until arr.length())
                .map { arr.getJSONObject(it) }
                .firstOrNull { it.optString("finalidad") == "comunicaciones_comerciales" }
            if (latestCommercial != null) {
                commercialConsent = latestCommercial.optBoolean("concedido")
            }
        }
        privacyRequests = data.optJSONArray("solicitudes_privacidad").list { array ->
            val req = array.getJSONObject(this)
            PrivacyRequestItem(
                id = req.getInt("id"),
                type = req.optString("tipo"),
                status = req.optString("estado"),
                requestedAt = localDate(req.optString("solicitada_en"))
            )
        }
        data.optJSONObject("preferences")?.let { preferences ->
            orderEmails = preferences.optBoolean("order_emails", true)
            promoEmails = preferences.optBoolean("promo_emails", true)
            preferredPayment = preferences.optString("preferred_payment", "Efectivo")
            notifications = preferences.optBoolean("show_notification_badge", true)
        }
        niubizAvailable = data.optBoolean("niubiz_available")
    }
    fun quantity(id: Int) = cart[id] ?: 0
    fun setQuantity(id: Int, quantity: Int) {
        if (busy || (quantity > 0 && demoProducts.none { it.id == id && it.available })) return
        cart = cart.toMutableMap().apply { if (quantity <= 0) remove(id) else put(id, quantity.coerceAtMost(20)) }; save()
    }
    fun add(id: Int, quantity: Int = 1) = setQuantity(id, quantity(id) + quantity)
    fun favorite(id: Int) {
        favorites = if (id in favorites) favorites - id else favorites + id
        if (user != null) queue("favorite:$id", "api/mobile/favorites/$id", "PUT", JSONObject().put("favorited", id in favorites))
        save()
    }
    fun applyCoupon(value: String) { coupon = value.trim().uppercase(Locale.ROOT); save() }
    fun profile(newName: String, newPhone: String) { name = newName.trim(); phone = newPhone.trim(); save() }
    suspend fun saveProfile(newName: String, newPhone: String) {
        require(user != null) { "Ingresa a tu cuenta." }
        require(newName.trim().length in 3..100 && newPhone.length <= 30) { "Revisa tu nombre y celular." }
        queue("profile", "api/mobile/profile", "POST", JSONObject().put("name", newName.trim()).put("phone", newPhone.trim()))
        profile(newName, newPhone)
        refresh()
    }
    suspend fun lookupDocument(type: String, number: String): String {
        require(user != null) { "Ingresa a tu cuenta." }
        val result = withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/document-lookup?type=${android.net.Uri.encode(type)}&number=${android.net.Uri.encode(number)}")
        }
        return result.getString("name")
    }
    suspend fun saveFullProfile(
        newName: String,
        newPhone: String,
        docType: String,
        docNumber: String,
        newBirthDate: String = birthDate,
        contactChannel: String = preferredContactChannel
    ) {
        require(user != null) { "Ingresa a tu cuenta." }
        require(newName.trim().length in 3..160) { "El nombre debe tener al menos 3 caracteres." }
        val payload = JSONObject()
            .put("name", newName.trim())
            .put("phone", newPhone.trim())
            .put("document_type", docType)
            .put("document_number", docNumber.trim())
            .put("canal_contacto_preferido", contactChannel)
        if (newBirthDate.trim().matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
            payload.put("birth_date", newBirthDate.trim())
        }
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/profile", "POST", payload)
        }
        name = newName.trim(); phone = newPhone.trim()
        documentType = docType; documentNumber = docNumber.trim()
        birthDate = newBirthDate.trim(); preferredContactChannel = contactChannel
        refreshAccount()
    }
    suspend fun updateConsent(purpose: String, granted: Boolean) {
        require(user != null) { "Ingresa a tu cuenta." }
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/consents", "POST", JSONObject().put("finalidad", purpose).put("concedido", granted))
        }
        refreshAccount()
    }
    suspend fun requestPrivacy(type: String) {
        require(user != null) { "Ingresa a tu cuenta." }
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/privacy", "POST", JSONObject().put("tipo", type))
        }
        refreshAccount()
    }
    suspend fun changePassword(current: String, newPass: String, confirm: String) {
        require(user != null) { "Inicia sesión para cambiar tu contraseña." }
        require(newPass.length >= 10) { "La nueva contraseña debe tener al menos 10 caracteres." }
        require(newPass == confirm) { "Las contraseñas no coinciden." }
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/password", "POST", JSONObject()
                .put("current_password", current)
                .put("password", newPass)
                .put("password_confirmation", confirm))
        }
    }

    suspend fun savePreferences(
        receiveOrderEmails: Boolean = orderEmails,
        receivePromoEmails: Boolean = promoEmails,
        showNotifications: Boolean = notifications,
        paymentPreference: String = preferredPayment
    ) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/preferences", "POST", JSONObject()
                .put("order_emails", receiveOrderEmails)
                .put("promo_emails", receivePromoEmails)
                .put("show_notification_badge", showNotifications)
                .put("preferred_payment", paymentPreference))
        }
        refreshAccount()
    }

    suspend fun savePaymentMethod(method: JSONObject) {
        withContext(Dispatchers.IO) { BackendClient.request("api/mobile/payment-methods", "POST", method) }
        refreshAccount()
    }

    suspend fun setDefaultPaymentMethod(methodId: String) {
        withContext(Dispatchers.IO) { BackendClient.request("api/mobile/payment-methods/${android.net.Uri.encode(methodId)}/default", "POST") }
        refreshAccount()
    }

    suspend fun deletePaymentMethod(methodId: String) {
        withContext(Dispatchers.IO) { BackendClient.request("api/mobile/payment-methods/${android.net.Uri.encode(methodId)}", "DELETE") }
        refreshAccount()
    }

    suspend fun createSupportTicket(subject: String, category: String, message: String) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/support", "POST", JSONObject()
                .put("subject", subject.trim()).put("category", category).put("priority", "normal").put("message", message.trim()))
        }
        refreshAccount()
    }

    suspend fun replySupportTicket(ticketId: Long, message: String) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/support/$ticketId/reply", "POST", JSONObject().put("message", message.trim()))
        }
        refreshAccount()
    }

    suspend fun rescheduleReservation(id: String, date: String, time: String, people: Int) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/reservations/$id/reschedule", "POST", JSONObject()
                .put("date", date).put("time", time).put("people", people))
        }
        refreshAccount()
    }

    suspend fun modifyOrder(order: DemoOrder, notes: String, recipientPhone: String, address: String, district: String) {
        require(order.status == "Pendiente") { "Solo puedes modificar un pedido pendiente." }
        val payload = JSONObject().put("notes", notes.take(300))
        if (order.mode == "Delivery") {
            payload.put("recipient_phone", recipientPhone.take(30))
                .put("address_line", address.take(255)).put("district", district.take(100))
        }
        withContext(Dispatchers.IO) { BackendClient.request("api/mobile/orders/${order.serverId}/modify", "POST", payload) }
        refreshAccount()
    }

    suspend fun startOrderPayment(order: DemoOrder): String {
        require(niubizAvailable && order.paymentStatus == "Pendiente" && !order.hasDiningSession) {
            "El pago en línea no está disponible para este pedido."
        }
        return withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/orders/${order.serverId}/pay", "POST").getString("checkout_url")
        }
    }

    suspend fun deactivateAccount(password: String) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/account/deactivate", "POST", JSONObject().put("password", password))
        }
    }

    suspend fun deleteAccount(password: String, confirmation: String) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/account/delete", "POST", JSONObject()
                .put("password", password).put("confirmation", confirmation))
        }
    }

    suspend fun sendEmailVerification(): String? {
        val result = withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/verify/send", "POST", JSONObject().put("channel", "email"))
        }
        return result.optString("dev_code").takeIf { it.isNotBlank() && it != "null" }
    }

    suspend fun confirmEmailVerification(code: String) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/verify/confirm", "POST", JSONObject().put("channel", "email").put("code", code))
        }
        refreshAccount()
    }
    suspend fun redeemReward(rewardId: Int) {
        require(user != null) { "Inicia sesión para canjear recompensas." }
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/loyalty/redeem", "POST", JSONObject().put("reward_id", rewardId))
        }
        refreshAccount()
    }
    suspend fun submitReview(orderId: Long, productId: Int, rating: Int, comment: String) {
        require(user != null) { "Inicia sesión para calificar." }
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/reviews", "POST", JSONObject()
                .put("order_id", orderId)
                .put("product_id", productId)
                .put("rating", rating)
                .put("comment", comment))
        }
        refreshAccount()
    }
    suspend fun setDefaultAddress(id: String) {
        withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/addresses/$id/default", "POST")
        }
        refreshAccount()
    }
    fun notificationSetting(value: Boolean) { notifications = value; save() }
    suspend fun addAddress(label: String, street: String, district: String, reference: String, isDefault: Boolean = false): DeliveryAddress {
        val result = withContext(Dispatchers.IO) {
            BackendClient.request("api/mobile/addresses", "POST", JSONObject()
                .put("label", label)
                .put("address_line", street)
                .put("district", district)
                .put("reference", reference)
                .put("phone", phone)
                .put("is_default", if (isDefault) 1 else 0))
        }
        refreshAccount()
        return addresses.first { it.id == result.getLong("id").toString() }
    }
    suspend fun removeAddress(id: String) {
        withContext(Dispatchers.IO) { BackendClient.request("api/mobile/addresses/$id", "DELETE") }
        refreshAccount()
    }
    suspend fun order(delivery: Boolean, address: DeliveryAddress?, payment: String, note: String): DemoOrder {
        require(user != null && !sessionExpired) { "Ingresa a tu cuenta para confirmar el pedido." }
        check(!busy) { "Tu pedido se esta procesando." }; require(cart.isNotEmpty()) { "Tu carrito esta vacio." }
        require(!delivery || address != null) { "Selecciona una direccion." }; busy = true
        try {
            val snapshot = cart.toMap(); save()
            val items = JSONArray(snapshot.map { (id, quantity) -> JSONObject().put("product_id", id).put("quantity", quantity) })
            val payload = JSONObject().put("customer_name", name).put("email", user.email).put("phone", phone).put("consent", true)
                .put("order_type", if (delivery) "Delivery" else "Para llevar").put("payment_preference", when {
                    payment.contains("Yape", true) || payment.contains("Plin", true) -> "Yape/Plin"
                    payment.contains("Tarjeta", true) -> "Tarjeta al recibir"
                    else -> "Efectivo"
                }).put("notes", note).put("coupon_code", coupon).put("checkout_key", checkoutKey).put("items", items)
            if (delivery && address != null) { payload.put("saved_address_id", address.id.toLong()).put("address_line", address.street).put("district", address.district).put("reference", address.reference) }
            val result = withContext(Dispatchers.IO) { BackendClient.request("api/mobile/checkout", "POST", payload) }
            val order = DemoOrder(result.getString("order_number"), java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("es", "PE")).format(java.util.Date()), snapshot,
                Math.round(result.getDouble("total")*100).toInt(), if (delivery) "Delivery" else "Para llevar", address?.let { "${it.street}, ${it.district}" } ?: "Recojo en DESEGO", payment, note, "Pendiente", result.getLong("order_id"), demoProducts.associate { it.id to it.name }, demoProducts.associate { it.id to it.price })
            orders = listOf(order) + orders.filterNot { it.serverId == order.serverId }; cart = emptyMap(); coupon = ""; checkoutKey = UUID.randomUUID().toString(); save()
            runCatching { refreshAccount() }
            return orders.firstOrNull { it.serverId == order.serverId } ?: order
        } finally { busy = false }
    }
    suspend fun cancel(id: String) {
        val order = orders.first { it.id == id }
        withContext(Dispatchers.IO) { BackendClient.request("api/mobile/orders/${order.serverId}/cancel", "POST") }; refreshAccount()
    }
    fun reorder(order: DemoOrder) { order.items.forEach { (id, qty) -> add(id, qty) } }
    suspend fun reserve(date: String, time: String, people: Int) {
        require(user != null && !sessionExpired) { "Ingresa a tu cuenta para reservar." }
        val parsed = SimpleDateFormat("dd/MM/yyyy", Locale.ROOT).parse(date)!!
        val iso = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(parsed)
        withContext(Dispatchers.IO) { BackendClient.request("api/mobile/reservations", "POST", JSONObject().put("customer_name", name).put("phone", phone).put("email", user.email).put("date", iso).put("time", time).put("people", people)) }; refreshAccount()
    }
    suspend fun cancelReservation(id: String) { withContext(Dispatchers.IO) { BackendClient.request("api/mobile/reservations/$id/cancel", "POST") }; refreshAccount() }
    private fun save() {
        database.write(scope, "state", JSONObject().put("checkoutKey", checkoutKey).put("name", name).put("phone", phone)
            .put("cart", JSONObject(cart.mapKeys { it.key.toString() })).put("favorites", JSONArray(favorites.toList())).put("coupon", coupon).put("notifications", notifications))
    }
    private fun queue(resource: String, path: String, method: String, payload: JSONObject) {
        database.enqueue(scope, resource, path, method, payload)
        pendingChanges = database.pending(scope).size
        StoreSync.schedule(context)
    }
    fun close() { closed = true; database.close() }
    private fun readCart(json: JSONObject?): Map<Int, Int> = json?.keys()?.asSequence()?.mapNotNull { key -> key.toIntOrNull()?.let { it to json.optInt(key).coerceIn(0, 20) } }?.filter { it.second > 0 }?.toMap() ?: emptyMap()
    private fun localDate(raw: String): String {
        if (raw.isBlank() || raw == "null") return ""
        return runCatching {
            val cleaned = raw.trim()
                .replace('T', ' ')
                .replace(Regex("\\.\\d+"), "")
                .removeSuffix("Z")
                .replace(Regex("([+-]\\d{2}:?\\d{2})$"), "")
                .trim()
            val parser = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
            SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("es", "PE")).apply { timeZone = TimeZone.getTimeZone("America/Lima") }.format(parser.parse(cleaned)!!)
        }.getOrDefault(raw)
    }
    private fun <T> JSONArray?.list(block: Int.(JSONArray) -> T): List<T> = if (this == null) emptyList() else (0 until length()).mapNotNull { runCatching { block(it, this) }.getOrNull() }
}
