package com.kaios.runner.services

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.provider.ContactsContract

class ContactsService(private val context: Context) {

    fun getContacts(): List<Map<String, Any>> {
        val contacts = mutableListOf<Map<String, Any>>()
        val resolver: ContentResolver = context.contentResolver

        try {
            val cursor = resolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                null, null, null, null
            )
            cursor?.use { c ->
                val nameIndex = c.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                val idIndex = c.getColumnIndex(ContactsContract.Contacts._ID)

                while (c.moveToNext()) {
                    val id = c.getString(idIndex)
                    val name = c.getString(nameIndex) ?: "Unknown"

                    val phones = getPhoneNumbers(resolver, id)
                    val emails = getEmails(resolver, id)

                    contacts.add(mapOf(
                        "id" to id,
                        "name" to name,
                        "tel" to phones,
                        "email" to emails
                    ))
                }
            }
        } catch (e: SecurityException) {
            // Permission not granted
        }

        return contacts
    }

    fun addContact(data: Map<String, Any>): Boolean {
        return try {
            val name = data["name"] as? String ?: data["givenName"] as? String ?: "Added Contact"
            val tel = when (val t = data["tel"]) {
                is List<*> -> (t.firstOrNull() as? Map<*, *>)?.get("number") as? String
                is Map<*, *> -> t["number"] as? String
                is String -> t
                else -> null
            }
            val email = when (val e = data["email"]) {
                is List<*> -> (e.firstOrNull() as? Map<*, *>)?.get("value") as? String
                    ?: e.firstOrNull()?.toString()
                is String -> e
                else -> null
            }

            val ops = ArrayList<android.content.ContentProviderOperation>()

            // 1. Insert raw contact — the index (0) will be back-referenced
            ops.add(android.content.ContentProviderOperation.newInsert(
                ContactsContract.RawContacts.CONTENT_URI
            ).withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build())

            // 2. Structured name with back reference to op 0 (raw contact)
            ops.add(android.content.ContentProviderOperation.newInsert(
                ContactsContract.Data.CONTENT_URI
            ).withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, name)
                .build())

            // 3. Phone number
            if (tel != null) {
                ops.add(android.content.ContentProviderOperation.newInsert(
                    ContactsContract.Data.CONTENT_URI
                ).withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, tel)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE,
                        ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                    .build())
            }

            // 4. Email
            if (email != null) {
                ops.add(android.content.ContentProviderOperation.newInsert(
                    ContactsContract.Data.CONTENT_URI
                ).withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, email)
                    .withValue(ContactsContract.CommonDataKinds.Email.TYPE,
                        ContactsContract.CommonDataKinds.Email.TYPE_HOME)
                    .build())
            }

            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun getPhoneNumbers(resolver: ContentResolver, contactId: String): List<Map<String, String>> {
        val numbers = mutableListOf<Map<String, String>>()
        val cursor = resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            null,
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
            arrayOf(contactId),
            null
        )
        cursor?.use { c ->
            val numIndex = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeIndex = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
            while (c.moveToNext()) {
                val num = c.getString(numIndex) ?: continue
                val type = c.getInt(typeIndex)
                numbers.add(mapOf(
                    "number" to num,
                    "type" to type.toString()
                ))
            }
        }
        return numbers
    }

    private fun getEmails(resolver: ContentResolver, contactId: String): List<String> {
        val emails = mutableListOf<String>()
        val cursor = resolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            null,
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
            arrayOf(contactId),
            null
        )
        cursor?.use { c ->
            val addrIndex = c.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
            while (c.moveToNext()) {
                val addr = c.getString(addrIndex)
                if (addr != null) emails.add(addr)
            }
        }
        return emails
    }
}
