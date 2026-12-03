package pl.stanislawtlolka.phonetolinux

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Endpoint plugin responsible for fetching the device contacts list.
 * Returns properly escaped JSON for the Linux desktop application.
 */
class ContactsEndpoint : EndpointHandler {
    override val path = "/contacts"

    override fun handle(requestLine: String, context: Context): EndpointResponse {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return EndpointResponse(statusCode = "403 Forbidden", body = "[]")
        }

        val contactsArray = JSONArray()
        val cursor = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null,
            null,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
        )
        cursor?.use {
            val nameIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (it.moveToNext()) {
                val name = if (nameIdx != -1) it.getString(nameIdx) ?: "Unknown" else "Unknown"
                val number = if (numberIdx != -1) it.getString(numberIdx) ?: "" else ""
                contactsArray.put(
                    JSONObject().apply {
                        put("name", name)
                        put("phone", number)
                    }
                )
            }
        }
        return EndpointResponse(body = contactsArray.toString())
    }
}
