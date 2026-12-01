package com.desego.iu.store

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

private data class PaymentOption(val type: String, val label: String)

private val paymentOptions = listOf(
    PaymentOption("cash", "Efectivo"),
    PaymentOption("cash_change", "Efectivo con vuelto"),
    PaymentOption("yape", "Yape"),
    PaymentOption("plin", "Plin"),
    PaymentOption("card", "Tarjeta"),
    PaymentOption("card_pickup", "Tarjeta en local"),
    PaymentOption("card_delivery", "Tarjeta en delivery"),
    PaymentOption("niubiz", "Niubiz")
)

@Composable
fun AccountPaymentsSection(state: StoreState, scope: CoroutineScope, message: (String) -> Unit) {
    var selectedType by rememberSaveable { mutableStateOf("cash") }
    var phone by rememberSaveable { mutableStateOf("") }
    var holder by rememberSaveable { mutableStateOf("") }
    var last4 by rememberSaveable { mutableStateOf("") }
    var expiry by rememberSaveable { mutableStateOf("") }
    var changeAmount by rememberSaveable { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<AccountPaymentMethod?>(null) }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color.White), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Agregar método de pago", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Navy)
                    Text("Solo se guardan los datos necesarios para identificar tu preferencia. No ingreses el número completo de una tarjeta.", color = Muted, fontSize = 12.sp)
                    paymentOptions.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { option ->
                                FilterChip(
                                    selected = selectedType == option.type,
                                    onClick = { selectedType = option.type },
                                    label = { Text(option.label, fontSize = 12.sp) }
                                )
                            }
                        }
                    }
                    when (selectedType) {
                        "yape", "plin" -> OutlinedTextField(
                            value = phone, onValueChange = { phone = it.filter(Char::isDigit).take(9) },
                            label = { Text("Celular afiliado (9 dígitos)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            modifier = Modifier.fillMaxWidth(), singleLine = true
                        )
                        "card" -> {
                            OutlinedTextField(
                                value = last4, onValueChange = { last4 = it.filter(Char::isDigit).take(4) },
                                label = { Text("Últimos 4 dígitos") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(), singleLine = true
                            )
                            OutlinedTextField(
                                value = expiry, onValueChange = { expiry = it.take(7) }, label = { Text("Vencimiento MM/AA (opcional)") },
                                modifier = Modifier.fillMaxWidth(), singleLine = true
                            )
                        }
                        "cash_change" -> OutlinedTextField(
                            value = changeAmount, onValueChange = { changeAmount = it.filter(Char::isDigit).take(3) },
                            label = { Text("Necesito vuelto de (S/)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(), singleLine = true
                        )
                    }
                    OutlinedTextField(value = holder, onValueChange = { holder = it.take(100) }, label = { Text("Titular (opcional)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Button(
                        onClick = {
                            val payload = JSONObject().put("type", selectedType).put("holder_name", holder)
                            if (selectedType in listOf("yape", "plin")) payload.put("phone", phone)
                            if (selectedType == "card") payload.put("brand", "Visa").put("last4", last4).put("expiry", expiry)
                            if (selectedType == "cash_change") payload.put("change_amount", changeAmount.toIntOrNull() ?: 0)
                            saving = true
                            scope.launch {
                                runCatching { state.savePaymentMethod(payload) }
                                    .onSuccess { message("Método de pago guardado."); phone = ""; holder = ""; last4 = ""; expiry = ""; changeAmount = "" }
                                    .onFailure { message(it.message ?: "No se pudo guardar el método.") }
                                saving = false
                            }
                        },
                        enabled = !saving && when (selectedType) {
                            "yape", "plin" -> phone.length == 9
                            "card" -> last4.length == 4
                            "cash_change" -> (changeAmount.toIntOrNull() ?: 0) >= 10
                            else -> true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (saving) "Guardando…" else "Guardar método") }
                }
            }
        }

        item { Text("Métodos guardados", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Navy) }

        if (state.paymentMethods.isEmpty()) {
            item { EmptyState(Icons.Default.CreditCard, "Aún no guardaste métodos", "Tus preferencias se sincronizarán con tu cuenta de la web.") }
        } else {
            items(state.paymentMethods, key = { it.id }) { method ->
                Card(colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color.White), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row {
                            Column(Modifier.weight(1f)) {
                                Text(method.label, fontWeight = FontWeight.Bold, color = Navy)
                                val details = listOf(method.brand.takeIf { it.isNotBlank() }?.let { "$it •••• ${method.last4}" }, method.phone.takeIf { it.isNotBlank() }, method.expiry.takeIf { it.isNotBlank() })
                                    .filterNotNull().joinToString(" · ")
                                if (details.isNotBlank()) Text(details, fontSize = 12.sp, color = Muted)
                                if (method.holderName.isNotBlank()) Text("Titular: ${method.holderName}", fontSize = 12.sp, color = Muted)
                            }
                            if (method.isDefault) AssistChip(onClick = {}, label = { Text("Principal") })
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!method.isDefault) TextButton(onClick = {
                                scope.launch {
                                    runCatching { state.setDefaultPaymentMethod(method.id) }
                                        .onSuccess { message("Método principal actualizado.") }
                                        .onFailure { message(it.message ?: "No se pudo actualizar.") }
                                }
                            }) { Text("Usar por defecto") }
                            TextButton(onClick = { deleting = method }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Eliminar") }
                        }
                    }
                }
            }
        }
    }

    deleting?.let { method ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Eliminar método de pago") },
            text = { Text("Se quitará ${method.label} de tu cuenta.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    scope.launch {
                        runCatching { state.deletePaymentMethod(method.id) }
                            .onSuccess { message("Método eliminado.") }
                            .onFailure { message(it.message ?: "No se pudo eliminar.") }
                    }
                }) { Text("Eliminar") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancelar") } }
        )
    }
}
