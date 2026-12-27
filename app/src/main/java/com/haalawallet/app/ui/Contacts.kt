package com.haalawallet.app.ui

import android.content.Context
import android.provider.ContactsContract

/** Reads contacts only; the app never inserts, edits, or deletes system contacts. */
fun readContact(context: Context, uri: android.net.Uri): ContactPick? {
    val result = context.contentResolver.query(uri, null, null, null, null) ?: return null
    result.use { cursor ->
        val nameIndex = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
        var name: String? = null
        if (cursor.moveToFirst() && nameIndex >= 0) name = cursor.getString(nameIndex)
        val idIndex = cursor.getColumnIndex(ContactsContract.Contacts._ID)
        val contactId = if (cursor.moveToFirst() && idIndex >= 0) cursor.getString(idIndex) else null
        val phones = if (contactId == null) emptyList() else readPhones(context, contactId)
        return name?.let { ContactPick(it, phones) }
    }
}

private fun readPhones(context: Context, contactId: String): List<String> {
    val phones = linkedSetOf<String>()
    context.contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
        ContactsContract.CommonDataKinds.Phone.CONTACT_ID + "=?",
        arrayOf(contactId),
        null
    )?.use { cursor ->
        val index = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
        while (cursor.moveToNext() && index >= 0) cursor.getString(index)?.trim()?.takeIf { it.isNotEmpty() }?.let(phones::add)
    }
    return phones.toList()
}

data class ContactPick(val name: String, val phones: List<String>)
