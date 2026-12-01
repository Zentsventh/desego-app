package com.desego.iu.store

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SupportAgent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val ticketCategories = listOf(
    "orders" to "Pedidos",
    "reservations" to "Reservas",
    "loyalty" to "Fidelización",
    "billing" to "Pagos y comprobantes",
    "access" to "Acceso a mi cuenta",
    "other" to "Otro"
)

@Composable
fun SupportTicketsSection(state: StoreState, scope: CoroutineScope, message: (String) -> Unit) {
    var subject by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("orders") }
    var busy by remember { mutableStateOf(false) }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color.White), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Default.SupportAgent, contentDescription = null, tint = Ocean)
                    Text("Crear solicitud de soporte", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Navy)
                    Text("Tu consulta quedará vinculada a tu cuenta y podrás continuar la conversación desde aquí.", fontSize = 12.sp, color = Muted)
                    OutlinedTextField(subject, { subject = it.take(180) }, label = { Text("Asunto") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Text("Categoría", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    ticketCategories.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { (key, label) ->
                                FilterChip(selected = category == key, onClick = { category = key }, label = { Text(label, fontSize = 11.sp) })
                            }
                        }
                    }
                    OutlinedTextField(body, { body = it.take(2000) }, label = { Text("Cuéntanos cómo podemos ayudarte") }, modifier = Modifier.fillMaxWidth(), minLines = 4)
                    Button(
                        onClick = {
                            busy = true
                            scope.launch {
                                runCatching { state.createSupportTicket(subject, category, body) }
                                    .onSuccess { subject = ""; body = ""; message("Solicitud enviada. Ya aparece en tus tickets.") }
                                    .onFailure { message(it.message ?: "No se pudo enviar la solicitud.") }
                                busy = false
                            }
                        },
                        enabled = !busy && subject.trim().length >= 4 && body.trim().length >= 5,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (busy) "Enviando…" else "Enviar solicitud") }
                }
            }
        }

        item { Text("Mis solicitudes", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Navy) }

        if (state.supportTickets.isEmpty()) {
            item { EmptyState(Icons.Default.SupportAgent, "No tienes tickets", "Las solicitudes que envíes aparecerán aquí.") }
        } else {
            items(state.supportTickets, key = { it.id }) { ticket ->
                var reply by rememberSaveable(ticket.id) { mutableStateOf("") }
                var replying by remember(ticket.id) { mutableStateOf(false) }
                Card(colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color.White), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row {
                            Column(Modifier.weight(1f)) {
                                Text(ticket.subject, fontWeight = FontWeight.Bold, color = Navy)
                                Text("${ticket.number} · ${ticketCategories.firstOrNull { it.first == ticket.category }?.second ?: ticket.category}", fontSize = 11.sp, color = Muted)
                            }
                            AssistChip(onClick = {}, label = { Text(ticket.status.replace('_', ' ')) })
                        }
                        ticket.messages.forEach { item ->
                            Surface(color = if (item.isCustomer) Sand else androidx.compose.ui.graphics.Color(0xFFEFF6FF), shape = RoundedCornerShape(10.dp)) {
                                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(if (item.isCustomer) "Tú" else item.author, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Navy)
                                    Text(item.message, fontSize = 13.sp, color = Navy)
                                }
                            }
                        }
                        OutlinedTextField(reply, { reply = it.take(2000) }, label = { Text("Responder") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
                        Button(
                            onClick = {
                                replying = true
                                scope.launch {
                                    runCatching { state.replySupportTicket(ticket.id, reply) }
                                        .onSuccess { reply = ""; message("Respuesta enviada.") }
                                        .onFailure { message(it.message ?: "No se pudo responder.") }
                                    replying = false
                                }
                            },
                            enabled = !replying && reply.trim().length >= 2,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (replying) "Enviando…" else "Enviar respuesta") }
                    }
                }
            }
        }
    }
}
