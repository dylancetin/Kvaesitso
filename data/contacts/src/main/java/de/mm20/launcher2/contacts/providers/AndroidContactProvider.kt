package de.mm20.launcher2.contacts.providers

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.os.Build
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.util.Log
import androidx.core.database.getLongOrNull
import androidx.core.database.getStringOrNull
import de.mm20.launcher2.ktx.distinctByEquality
import de.mm20.launcher2.search.Contact
import de.mm20.launcher2.search.contact.ContactInfoType
import de.mm20.launcher2.search.contact.CustomContactAction
import de.mm20.launcher2.search.contact.EmailAddress
import de.mm20.launcher2.search.contact.PhoneNumber
import de.mm20.launcher2.search.contact.PostalAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A contact provider that uses the Android ContactsContract API to search for contacts.
 */
internal class AndroidContactProvider(
    private val context: Context,
) : ContactProvider {
    override suspend fun search(
        query: String,
        allowNetwork: Boolean
    ): List<Contact> {
        val results = withContext(Dispatchers.IO) {
            val contactKeys = linkedMapOf<Long, String>()
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_FILTER_URI.buildUpon().appendPath(query).build(),
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY),
                null, null, null
            )?.use {
                while (it.moveToNext()) {
                    contactKeys[it.getLong(0)] = it.getStringOrNull(1) ?: continue
                }
            }
            // The filter only matches name prefixes, and its collation keeps letters like the
            // Turkish dotless ı apart from i (so "isik" would not find "Işık"). Add contacts whose
            // names contain the query, ignoring case and accents of all letters.
            if (contactKeys.size < 16) {
                val extraIds = searchContactIdsByName(query).filter { it !in contactKeys }
                contactKeys.putAll(getLookupKeys(extraIds.take(16 - contactKeys.size)))
            }
            getContacts(contactKeys).take(16)
        }
        return results
    }

    /**
     * Ids of contacts with a raw contact whose name contains [query], ignoring case and accents.
     */
    private fun searchContactIdsByName(query: String): Set<Long> {
        val proj = arrayOf(ContactsContract.RawContacts.CONTACT_ID)
        val columns = listOf(
            ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY,
            ContactsContract.RawContacts.DISPLAY_NAME_ALTERNATIVE,
            ContactsContract.RawContacts.PHONETIC_NAME,
            ContactsContract.RawContacts.SORT_KEY_PRIMARY,
        )
        // LIKE only ignores the case of ASCII letters (so "ismail" would not find "İsmail"),
        // GLOB with per-letter character classes ignores case and accents of all letters.
        val cursor = try {
            val glob = ContactNamePattern.glob(query)
            context.contentResolver.query(
                ContactsContract.RawContacts.CONTENT_URI, proj,
                columns.joinToString(" OR ") { "$it GLOB ?" },
                Array(columns.size) { glob }, null
            )
        } catch (e: RuntimeException) {
            // Not expected, but contacts providers may restrict the SQL they accept
            // (IllegalArgumentException, SQLiteException).
            Log.w("AndroidContactProvider", "GLOB query failed, falling back to LIKE", e)
            context.contentResolver.query(
                ContactsContract.RawContacts.CONTENT_URI, proj,
                columns.joinToString(" OR ") { "$it LIKE ?" },
                Array(columns.size) { "%$query%" }, null
            )
        } ?: return emptySet()
        val ids = linkedSetOf<Long>()
        cursor.use {
            while (it.moveToNext()) {
                it.getLongOrNull(0)?.let { id -> ids.add(id) }
            }
        }
        return ids
    }

    /**
     * Lookup keys of the given contacts, in the order of [ids]. Contacts that no longer exist are
     * left out.
     */
    private fun getLookupKeys(ids: List<Long>): Map<Long, String> {
        if (ids.isEmpty()) return emptyMap()
        val keys = mutableMapOf<Long, String>()
        context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY),
            "${ContactsContract.Contacts._ID} IN (${ids.joinToString(", ") { "?" }})",
            ids.map { it.toString() }.toTypedArray(),
            null
        )?.use {
            while (it.moveToNext()) {
                keys[it.getLong(0)] = it.getStringOrNull(1) ?: continue
            }
        }
        return ids.mapNotNull { id -> keys[id]?.let { id to it } }.toMap()
    }

    private fun getContacts(contactKeys: Map<Long, String>): List<Contact> {
        if (contactKeys.isEmpty()) return emptyList()
        val dataCursor = context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            null,
            "${ContactsContract.Data.CONTACT_ID} IN (${contactKeys.keys.joinToString(", ") { "?" }})",
            contactKeys.keys.map { it.toString() }.toTypedArray(),
            ContactsContract.Data.CONTACT_ID
        ) ?: return emptyList()
        val contacts = mutableMapOf<Long, Contact>()
        dataCursor.use {
            val contactIdColumn = it.getColumnIndexOrThrow(ContactsContract.Data.CONTACT_ID)
            if (it.moveToFirst()) {
                do {
                    val id = it.getLong(contactIdColumn)
                    val contact = readContact(it, id, contactKeys.getValue(id), contactIdColumn)
                    if (contact != null) contacts[id] = contact
                } while (!it.isAfterLast)
            }
        }
        return contactKeys.keys.mapNotNull { contacts[it] }
    }

    // Consumes one contact's sorted rows, leaving the cursor at the next contact or after the last row.
    private fun readContact(
        dataCursor: Cursor,
        id: Long,
        lookupKey: String,
        contactIdColumn: Int
    ): Contact? {
        var firstName: String? = null
        var lastName: String? = null
        var displayName: String? = null
        var nickname: String? = null
        var company: String? = null
        val phoneNumbers = mutableListOf<PhoneNumber>()
        val emailAddresses = mutableListOf<EmailAddress>()
        val postalAddresses = mutableListOf<PostalAddress>()
        val customActions = mutableListOf<CustomContactAction>()

        val mimeTypeColumn = dataCursor.getColumnIndex(ContactsContract.Data.MIMETYPE)
        val typeColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.Contactables.TYPE)
        val emailAddressColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
        val numberColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
        val addressColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS)
        val displayNameColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME)
        val givenNameColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME)
        val familyNameColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME)
        val nicknameColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.Nickname.NAME)
        val companyColumn =
            dataCursor.getColumnIndex(ContactsContract.CommonDataKinds.Organization.COMPANY)
        val accountTypeColumn =
            dataCursor.getColumnIndex(ContactsContract.Data.ACCOUNT_TYPE_AND_DATA_SET)

        val data3Column = dataCursor.getColumnIndex(ContactsContract.Data.DATA3)
        val idColumn = dataCursor.getColumnIndex(ContactsContract.Data._ID)
        do {
            when (dataCursor.getStringOrNull(mimeTypeColumn)) {
                ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE ->
                    dataCursor.getStringOrNull(emailAddressColumn)?.let {
                        emailAddresses += EmailAddress(
                            it,
                            when (dataCursor.getInt(typeColumn)) {
                                ContactsContract.CommonDataKinds.Email.TYPE_HOME -> ContactInfoType.Home
                                ContactsContract.CommonDataKinds.Email.TYPE_WORK -> ContactInfoType.Work
                                ContactsContract.CommonDataKinds.Email.TYPE_MOBILE -> ContactInfoType.Mobile
                                else -> ContactInfoType.Other
                            }
                        )
                    }

                ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE ->
                    dataCursor.getStringOrNull(numberColumn)?.let { phone ->
                        phoneNumbers += PhoneNumber(
                            phone,
                            when (dataCursor.getInt(typeColumn)) {
                                ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> ContactInfoType.Home
                                ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> ContactInfoType.Work
                                ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> ContactInfoType.Mobile
                                else -> ContactInfoType.Other
                            }
                        )
                    }

                ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE ->
                    dataCursor.getStringOrNull(addressColumn)?.let {
                        postalAddresses += PostalAddress(
                            it,
                            when (dataCursor.getInt(typeColumn)) {
                                ContactsContract.CommonDataKinds.StructuredPostal.TYPE_HOME -> ContactInfoType.Home
                                ContactsContract.CommonDataKinds.StructuredPostal.TYPE_WORK -> ContactInfoType.Work
                                else -> ContactInfoType.Other
                            }
                        )
                    }

                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE -> {
                    firstName = dataCursor.getStringOrNull(givenNameColumn)
                    lastName = dataCursor.getStringOrNull(familyNameColumn)
                    displayName = dataCursor.getStringOrNull(displayNameColumn)
                }

                ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE -> {
                    nickname = dataCursor.getStringOrNull(nicknameColumn)
                }

                ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                    if (company == null) {
                        company = dataCursor.getStringOrNull(companyColumn)?.takeIf { it.isNotBlank() }
                    }
                }

                else -> {
                    val uri = ContentUris.withAppendedId(
                        ContactsContract.Data.CONTENT_URI,
                        dataCursor.getLongOrNull(idColumn) ?: continue
                    )
                    val mimeType = dataCursor.getStringOrNull(mimeTypeColumn) ?: continue

                    val activity = context.packageManager.resolveActivity(
                        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeType), 0
                    ) ?: continue
                    customActions += CustomContactAction(
                        label = dataCursor.getStringOrNull(data3Column) ?: continue,
                        packageName = activity.activityInfo.packageName ?: continue,
                        mimeType = mimeType,
                        uri = uri,
                    )
                }
            }
        } while (dataCursor.moveToNext() && dataCursor.getLong(contactIdColumn) == id)

        val defaultCountryIso = context.resources.configuration.locales[0].country

        return AndroidContact(
            id = id,
            name = formatDisplayName(
                displayName = displayName,
                firstName = firstName,
                lastName = lastName,
                nickname = nickname,
                company = company
            ) ?: return null,
            phoneNumbers = phoneNumbers.sortedByDescending {
                it.number.count { !PhoneNumberUtils.isReallyDialable(it) }
            }.map {
                val formattedNumber =
                    PhoneNumberUtils.formatNumber(it.number, defaultCountryIso)
                        ?: return@map it
                it.copy(number = formattedNumber)
            }.distinctByEquality { a, b ->
                if (Build.VERSION.SDK_INT < 31) {
                    PhoneNumberUtils.compare(context, a.number, b.number)
                } else {
                    PhoneNumberUtils.areSamePhoneNumber(a.number, b.number, defaultCountryIso)
                }
            },
            emailAddresses = emailAddresses.distinct(),
            postalAddresses = postalAddresses.distinct(),
            customActions = customActions.distinct(),
            lookupKey = lookupKey,
            company = company,
        )
    }

    private fun formatDisplayName(
        displayName: String?,
        firstName: String?,
        lastName: String?,
        nickname: String?,
        company: String?,
    ): String? {
        if (!displayName.isNullOrBlank()) return displayName
        if (!firstName.isNullOrBlank() && !lastName.isNullOrBlank()) return "$firstName $lastName"
        if (!firstName.isNullOrBlank()) return firstName
        if (!lastName.isNullOrBlank()) return lastName
        if (!nickname.isNullOrBlank()) return nickname
        if (!company.isNullOrBlank()) return company
        return null
    }

    /**
     * Get a contact by its id, or null if it doesn't exist.
     */
    suspend fun get(id: Long): Contact? = withContext(Dispatchers.IO) {
        val cursor = context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts.LOOKUP_KEY),
            "${ContactsContract.Contacts._ID} = ?",
            arrayOf(id.toString()),
            null
        ) ?: return@withContext null
        val lookupKey = cursor.use {
            if (it.moveToNext()) it.getStringOrNull(0) ?: "" else return@withContext null
        }
        getContacts(mapOf(id to lookupKey)).firstOrNull()
    }
}