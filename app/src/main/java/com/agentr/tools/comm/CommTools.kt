package com.agentr.tools.comm

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentProviderOperation
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.Telephony
import android.telephony.SmsManager
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolRisk
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatTime
import com.agentr.tools.has
import com.agentr.tools.int
import com.agentr.tools.io
import com.agentr.tools.launchActivity
import com.agentr.tools.ok
import com.agentr.tools.permissionHint
import com.agentr.tools.reqStr
import com.agentr.tools.requirePermission
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.strList
import com.agentr.tools.tool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

fun communicationTools(): List<AgentTool> = listOf(
    makeCall, sendSms, readSms, searchContacts, createContact, readCallLog, composeEmail, whatsappMessage,
)

private val COMM = ToolCategory.COMMUNICATION

// ---- Contacts helpers -------------------------------------------------------------------------

private val phoneLike = Regex("^[+\\d][\\d\\s().\\-/*#]*$")

private fun digits(number: String) = number.filter { it.isDigit() }

/** Two numbers refer to the same line when their trailing 8 digits match (ignores country prefixes). */
private fun samePhone(a: String, b: String): Boolean {
    val da = digits(a)
    val db = digits(b)
    if (da.isEmpty() || db.isEmpty()) return false
    val n = minOf(8, da.length, db.length)
    return da.takeLast(n) == db.takeLast(n)
}

private data class ContactPhone(val name: String, val number: String, val primary: Boolean)

private fun ToolContext.phonesMatching(name: String): List<ContactPhone> {
    val uri = Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, Uri.encode(name))
    return context.contentResolver.query(
        uri, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.IS_SUPER_PRIMARY), null, null, null,
    )?.use { c ->
        buildList {
            while (c.moveToNext()) add(ContactPhone(c.getString(0).orEmpty(), c.getString(1).orEmpty(), c.getInt(2) != 0))
        }
    }.orEmpty()
}

/** A phone number (as given) or the number of a contact found by name. Returns number to display label. */
private fun ToolContext.resolvePhone(to: String): Pair<String, String> {
    val target = to.trim()
    if (phoneLike.matches(target)) return target to target
    if (!has(Manifest.permission.READ_CONTACTS)) {
        fail(permissionHint("'$target' is not a phone number and the Contacts permission (READ_CONTACTS) needed to look it up") + " Alternatively ask the user for the number.")
    }
    val matches = phonesMatching(target)
    if (matches.isEmpty()) fail("No contact with a phone number matches '$target'. Use search_contacts or ask the user for the number.")
    val byName = matches.groupBy { it.name }
    val exact = byName.keys.filter { it.equals(target, ignoreCase = true) }
    val name = exact.singleOrNull() ?: byName.keys.singleOrNull()
        ?: fail("Several contacts match '$target': ${byName.keys.joinToString()}. Ask the user which one, or pass the number.")
    val numbers = byName.getValue(name)
    val chosen = numbers.firstOrNull { it.primary } ?: numbers.first()
    return chosen.number to "$name (${chosen.number})"
}

/** Contact display name for a number, or null. */
private fun ToolContext.contactNameFor(number: String, cache: MutableMap<String, String?>): String? {
    if (number.isBlank() || !has(Manifest.permission.READ_CONTACTS)) return null
    return cache.getOrPut(number) {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        runCatching {
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }
}

private fun Cursor.string(column: String): String? = getColumnIndex(column).takeIf { it >= 0 }?.let(::getString)
private fun Cursor.lng(column: String): Long = getColumnIndex(column).takeIf { it >= 0 }?.let(::getLong) ?: 0L
private fun Cursor.integer(column: String): Int = getColumnIndex(column).takeIf { it >= 0 }?.let(::getInt) ?: 0

// ---- Tools ------------------------------------------------------------------------------------

private val makeCall = tool(
    name = "make_call",
    title = "Llamar",
    category = COMM,
    description = "Place a phone call to a number or to a contact by name. With the phone permission the call starts immediately; otherwise the dialer opens with the number and someone must press call.",
    parameters = schema { string("to", "Phone number or contact name", required = true) },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Llamar a ${a.str("to")}" },
) { args ->
    val (number, label) = io { resolvePhone(args.reqStr("to")) }
    val uri = Uri.fromParts("tel", number, null)
    if (has(Manifest.permission.CALL_PHONE)) {
        context.launchActivity(Intent(Intent.ACTION_CALL, uri))
        ok("Calling $label.")
    } else {
        context.launchActivity(Intent(Intent.ACTION_DIAL, uri))
        ok("Opened the dialer with $label; the call button still has to be pressed (use screen tools if the user asked you to call). " + permissionHint("Direct calling (CALL_PHONE)"))
    }
}

private const val SMS_SENT_ACTION = "com.agentr.SMS_SENT"

private val sendSms = tool(
    name = "send_sms",
    title = "Enviar SMS",
    category = COMM,
    description = "Send an SMS text message to a phone number or a contact by name. With the SMS permission it is sent directly and delivery to the network is confirmed; otherwise the messaging app opens with the message prefilled and someone must press send.",
    parameters = schema {
        string("to", "Phone number or contact name", required = true)
        string("body", "Message text", required = true)
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "SMS a ${a.str("to")}: ${a.str("body").orEmpty().ellipsize(60)}" },
) { args ->
    val body = args.reqStr("body")
    val (number, label) = io { resolvePhone(args.reqStr("to")) }
    if (!has(Manifest.permission.SEND_SMS)) {
        context.launchActivity(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)).putExtra("sms_body", body))
        return@tool ok("Opened the messaging app with the SMS to $label prefilled; it still has to be sent (use screen tools to press send if the user asked). " + permissionHint("Direct sending (SEND_SMS)"))
    }
    val sms = context.getSystemService(SmsManager::class.java) ?: fail("This device cannot send SMS.")
    val parts = sms.divideMessage(body)
    val action = "$SMS_SENT_ACTION.${UUID.randomUUID()}"
    val remaining = AtomicInteger(parts.size)
    val failures = mutableListOf<Int>()
    val done = CompletableDeferred<Unit>()
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            synchronized(failures) { if (resultCode != Activity.RESULT_OK) failures += resultCode }
            if (remaining.decrementAndGet() == 0) done.complete(Unit)
        }
    }
    context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
    try {
        val sent = ArrayList(parts.indices.map { i ->
            PendingIntent.getBroadcast(
                context, i, Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
        })
        sms.sendMultipartTextMessage(number, null, parts, sent, null)
        if (withTimeoutOrNull(60_000) { done.await() } == null) {
            ok("SMS to $label handed to the radio (${parts.size} part(s)); no sent confirmation within 60 s.")
        } else if (failures.isEmpty()) {
            ok("SMS sent to $label (${parts.size} part(s)).")
        } else {
            fail("Sending the SMS to $label failed (error codes ${failures.joinToString()}). Check signal/airplane mode.")
        }
    } finally {
        context.unregisterReceiver(receiver)
    }
}

private val readSms = tool(
    name = "read_sms",
    title = "Leer SMS",
    category = COMM,
    description = "Read SMS messages, newest first. Filter by box (inbox, sent, all), by a text query in the body or sender, and/or by a contact name or number.",
    parameters = schema {
        string("box", "Which messages", enum = listOf("inbox", "sent", "all"))
        string("query", "Only messages whose body or address contains this text")
        string("contact", "Only messages exchanged with this contact name or number")
        integer("limit", "Maximum messages (default 20, max 200)")
    },
    summary = { a -> "Leer SMS${a.str("contact")?.let { " de $it" }.orEmpty()}" },
) { args ->
    requirePermission(Manifest.permission.READ_SMS, "SMS")
    val uri = when (args.str("box") ?: "inbox") {
        "sent" -> Telephony.Sms.Sent.CONTENT_URI
        "all" -> Telephony.Sms.CONTENT_URI
        else -> Telephony.Sms.Inbox.CONTENT_URI
    }
    val limit = (args.int("limit") ?: 20).coerceIn(1, 200)
    val query = args.str("query")?.takeIf { it.isNotBlank() }
    io {
        val contact = args.str("contact")?.takeIf { it.isNotBlank() }
        val contactNumbers: List<String>? = contact?.let { c ->
            if (phoneLike.matches(c.trim())) listOf(c) else {
                requirePermission(Manifest.permission.READ_CONTACTS, "Contacts")
                phonesMatching(c).map { it.number }.ifEmpty { fail("No contact with a phone number matches '$c'.") }
            }
        }
        val selection = query?.let { "(${Telephony.Sms.BODY} LIKE ? OR ${Telephony.Sms.ADDRESS} LIKE ?)" }
        val selArgs = query?.let { arrayOf("%$it%", "%$it%") }
        val names = HashMap<String, String?>()
        val lines = mutableListOf<String>()
        context.contentResolver.query(
            uri,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ),
            selection, selArgs, "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            while (lines.size < limit && c.moveToNext()) {
                val address = c.getString(0).orEmpty()
                if (contactNumbers != null && contactNumbers.none { samePhone(it, address) }) continue
                val who = contactNameFor(address, names)?.let { "$it <$address>" } ?: address
                val direction = if (c.getInt(3) == Telephony.Sms.MESSAGE_TYPE_SENT) "to" else "from"
                val unread = if (c.getInt(4) == 0) " [unread]" else ""
                lines += "${formatTime(c.getLong(2))} $direction $who$unread: ${c.getString(1).orEmpty()}"
            }
        }
        ok(if (lines.isEmpty()) "No messages found." else lines.joinToString("\n"))
    }
}

private val searchContacts = tool(
    name = "search_contacts",
    title = "Buscar contactos",
    category = COMM,
    description = "Search the phone's contacts by name, number or email and return their names, phone numbers and emails.",
    parameters = schema {
        string("query", "Name, number or email fragment; empty lists all contacts")
        integer("limit", "Maximum contacts (default 20, max 100)")
    },
    summary = { a -> "Buscar contacto: ${a.str("query").orEmpty()}" },
) { args ->
    requirePermission(Manifest.permission.READ_CONTACTS, "Contacts")
    val query = args.str("query")?.trim().orEmpty()
    val limit = (args.int("limit") ?: 20).coerceIn(1, 100)
    io {
        val resolver = context.contentResolver
        val uri = if (query.isEmpty()) ContactsContract.Contacts.CONTENT_URI
        else Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(query))
        val contacts = resolver.query(
            uri, arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null, null, "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
        )?.use { c -> buildList { while (size < limit && c.moveToNext()) add(c.getLong(0) to c.getString(1).orEmpty()) } }.orEmpty()
        if (contacts.isEmpty()) return@io ok("No contacts match '$query'.")
        val ids = contacts.joinToString(",") { it.first.toString() }
        fun collect(contentUri: Uri, idCol: String, valueCol: String): Map<Long, List<String>> =
            resolver.query(contentUri, arrayOf(idCol, valueCol), "$idCol IN ($ids)", null, null)?.use { c ->
                buildMap<Long, MutableList<String>> {
                    while (c.moveToNext()) c.getString(1)?.let { getOrPut(c.getLong(0)) { mutableListOf() }.add(it) }
                }
            }.orEmpty()
        val phones = collect(Phone.CONTENT_URI, Phone.CONTACT_ID, Phone.NUMBER)
        val emails = collect(Email.CONTENT_URI, Email.CONTACT_ID, Email.ADDRESS)
        ok(contacts.joinToString("\n") { (id, name) ->
            buildString {
                append(name)
                phones[id]?.distinctBy(::digits)?.let { append(" | phones: ${it.joinToString()}") }
                emails[id]?.distinct()?.let { append(" | emails: ${it.joinToString()}") }
            }
        })
    }
}

private val createContact = tool(
    name = "create_contact",
    title = "Crear contacto",
    category = COMM,
    description = "Create a new contact with a name and optional phone number and email. Without the contacts permission the contacts app opens prefilled and the user must save it.",
    parameters = schema {
        string("name", "Full name", required = true)
        string("phone", "Phone number")
        string("email", "Email address")
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Crear contacto ${a.str("name")}" },
) { args ->
    val name = args.reqStr("name")
    val phone = args.str("phone")?.takeIf { it.isNotBlank() }
    val email = args.str("email")?.takeIf { it.isNotBlank() }
    if (!has(Manifest.permission.WRITE_CONTACTS)) {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)
            .putExtra(ContactsContract.Intents.Insert.NAME, name)
        phone?.let { intent.putExtra(ContactsContract.Intents.Insert.PHONE, it) }
        email?.let { intent.putExtra(ContactsContract.Intents.Insert.EMAIL, it) }
        context.launchActivity(intent)
        return@tool ok("Opened the contacts app with '$name' prefilled; it still has to be saved. " + permissionHint("Writing contacts (WRITE_CONTACTS)"))
    }
    io {
        val ops = arrayListOf(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build(),
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                .withValue(StructuredName.DISPLAY_NAME, name)
                .build(),
        )
        phone?.let {
            ops += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
                .withValue(Phone.NUMBER, it)
                .withValue(Phone.TYPE, Phone.TYPE_MOBILE)
                .build()
        }
        email?.let {
            ops += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, Email.CONTENT_ITEM_TYPE)
                .withValue(Email.ADDRESS, it)
                .withValue(Email.TYPE, Email.TYPE_HOME)
                .build()
        }
        context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        ok("Contact '$name' created${phone?.let { " with phone $it" }.orEmpty()}${email?.let { " and email $it" }.orEmpty()}.")
    }
}

private val callTypes = mapOf(
    "incoming" to CallLog.Calls.INCOMING_TYPE,
    "outgoing" to CallLog.Calls.OUTGOING_TYPE,
    "missed" to CallLog.Calls.MISSED_TYPE,
    "rejected" to CallLog.Calls.REJECTED_TYPE,
    "blocked" to CallLog.Calls.BLOCKED_TYPE,
    "voicemail" to CallLog.Calls.VOICEMAIL_TYPE,
)

private val readCallLog = tool(
    name = "read_call_log",
    title = "Registro de llamadas",
    category = COMM,
    description = "Read recent calls (newest first) with number, contact name, type, date and duration. Optionally filter by type.",
    parameters = schema {
        string("type", "Only this call type", enum = listOf("all") + callTypes.keys)
        integer("limit", "Maximum calls (default 20, max 200)")
    },
    summary = { "Leer registro de llamadas" },
) { args ->
    requirePermission(Manifest.permission.READ_CALL_LOG, "Call log")
    val limit = (args.int("limit") ?: 20).coerceIn(1, 200)
    val type = args.str("type")?.takeIf { it != "all" }?.let { callTypes[it] ?: fail("Unknown call type '$it'.") }
    io {
        val lines = mutableListOf<String>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            type?.let { "${CallLog.Calls.TYPE} = ?" }, type?.let { arrayOf(it.toString()) }, "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            while (lines.size < limit && c.moveToNext()) {
                val number = c.string(CallLog.Calls.NUMBER).orEmpty().ifEmpty { "private number" }
                val who = c.string(CallLog.Calls.CACHED_NAME)?.takeIf { it.isNotBlank() }?.let { "$it <$number>" } ?: number
                val kind = callTypes.entries.firstOrNull { it.value == c.integer(CallLog.Calls.TYPE) }?.key ?: "other"
                val seconds = c.lng(CallLog.Calls.DURATION)
                lines += "${formatTime(c.lng(CallLog.Calls.DATE))} $kind $who (${seconds / 60}m ${seconds % 60}s)"
            }
        }
        ok(if (lines.isEmpty()) "No calls found." else lines.joinToString("\n"))
    }
}

private val composeEmail = tool(
    name = "compose_email",
    title = "Redactar correo",
    category = COMM,
    description = "Open the email app with a new message prefilled (recipients, subject, body). The message is not sent automatically: press send with screen tools if the user asked to send it.",
    parameters = schema {
        stringArray("to", "Recipient addresses", required = true)
        stringArray("cc", "CC addresses")
        string("subject", "Subject")
        string("body", "Message body")
    },
    summary = { a -> "Correo a ${a.strList("to")?.joinToString().orEmpty()}: ${a.str("subject").orEmpty()}" },
) { args ->
    val to = args.strList("to") ?: args.str("to")?.split(',', ';')?.map { it.trim() } ?: fail("Missing required argument 'to'")
    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
        .putExtra(Intent.EXTRA_EMAIL, to.toTypedArray())
    args.strList("cc")?.let { intent.putExtra(Intent.EXTRA_CC, it.toTypedArray()) }
    args.str("subject")?.let { intent.putExtra(Intent.EXTRA_SUBJECT, it) }
    args.str("body")?.let { intent.putExtra(Intent.EXTRA_TEXT, it) }
    context.launchActivity(intent)
    ok("Opened the email composer to ${to.joinToString()}. It has not been sent yet.")
}

private val whatsappPackages = listOf("com.whatsapp", "com.whatsapp.w4b")

private val whatsappMessage = tool(
    name = "whatsapp_message",
    title = "Mensaje de WhatsApp",
    category = COMM,
    description = "Open a WhatsApp chat with a phone number (international format with country code, e.g. +34600111222) or a contact name, with the text prefilled. The message is NOT sent: afterwards you must tap WhatsApp's send button using the screen tools. To reply to an existing WhatsApp notification prefer reply_to_notification.",
    parameters = schema {
        string("to", "Phone number in international format or contact name", required = true)
        string("text", "Message text", required = true)
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "WhatsApp a ${a.str("to")}: ${a.str("text").orEmpty().ellipsize(60)}" },
) { args ->
    val (number, label) = io { resolvePhone(args.reqStr("to")) }
    val phone = digits(number)
    if (!number.trim().startsWith("+") && phone.length <= 10) {
        fail("'$number' has no country code. Pass the number in international format (e.g. +34…).")
    }
    val uri = Uri.parse("https://wa.me/$phone?text=${Uri.encode(args.reqStr("text"))}")
    val pkg = whatsappPackages.firstOrNull { context.packageManager.getLaunchIntentForPackage(it) != null }
    val intent = Intent(Intent.ACTION_VIEW, uri)
    pkg?.let(intent::setPackage)
    context.launchActivity(intent)
    ok("Opened ${if (pkg != null) "WhatsApp" else "wa.me in the browser (WhatsApp is not installed)"} with the chat of $label and the text prefilled. Now take a screenshot/read the screen and tap the send button to send it.")
}
