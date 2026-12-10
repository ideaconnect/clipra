package tech.idct.clipra.core.engine.media

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Another app's provider for the items it shares (#338), as Files and Google Photos hand them
 * over: `content://<authority>/<id>`, with a display name and a type. An item removed from
 * [items] is gone, as once the grant has ended. [opens] counts the files opened.
 */
class SharingAppProvider : ContentProvider() {
    /** A shared item: its bytes, its name and its type. */
    class Item(val file: File, val name: String, val mime: String)

    val items = mutableMapOf<String, Item>()
    var opens = 0

    /** After this many opens, the item's bytes are [changed], as an item edited while copied. */
    var changeAfterOpens = Int.MAX_VALUE
    var changed: File? = null

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = items[uri.lastPathSegment]?.mime

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val item = items[uri.lastPathSegment] ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = columns.map { column ->
            when (column) {
                OpenableColumns.DISPLAY_NAME -> item.name
                OpenableColumns.SIZE -> item.file.length()
                else -> throw IllegalArgumentException("Invalid column $column")
            }
        }
        return MatrixCursor(columns).apply { addRow(row) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val item = items[uri.lastPathSegment] ?: throw FileNotFoundException(uri.toString())
        opens += 1
        val file = if (opens > changeAfterOpens) changed!! else item.file
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
