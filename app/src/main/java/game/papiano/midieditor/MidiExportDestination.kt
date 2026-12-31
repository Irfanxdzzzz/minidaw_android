package game.papiano.midieditor

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns

/** SAF normally returns the filename requested by CreateDocument, but another
 * provider can alter it. Only inspect/correct the actual returned output document;
 * the selected path, original project, and all other documents remain untouched. */
internal object MidiExportDestination {
    fun hasMidiExtension(name: String): Boolean =
        name.isNotBlank() && Regex("(?i)^.+\\.midi?$").matches(name) &&
            !name.startsWith(".")

    fun compatibleMime(type:String?):Boolean = type?.lowercase(java.util.Locale.ROOT) in setOf(
        "audio/midi","audio/x-midi","audio/mid","audio/sp-midi","application/x-midi","application/octet-stream")

    /** Use a fresh request suffix only when the provider returned a bad title. A
     * unique name avoids replacing another file by correcting a colliding suffix. */
    fun correctedName(name: String,token: String): String {
        val safe = ProjectStore.exportFileName(name.replace(Regex("(?i)\\.rtx$"),""))
        val raw = safe.replace(Regex("(?i)\\.midi?$"), "")
        // Stay comfortably below a common 255-byte filename limit even with Unicode.
        var limit=0
        var count=0
        while(limit<raw.length){
            val next=limit+Character.charCount(raw.codePointAt(limit))
            val bytes=raw.substring(limit,next).toByteArray(Charsets.UTF_8).size
            if(count+bytes>180)break
            limit=next;count+=bytes
        }
        val base=raw.substring(0,limit).trimEnd('.',' ').ifBlank{"Project"}
        return "$base-$token.mid"
    }

    /** No deletion or second creation; retrying Write under a different URI could
     * truncate a different document. The original MIDI bytes have already been
     * written, so unsupported naming correction yields a specific warning. */
    internal fun <D> verifyWrittenDocument(uri:D,token:String,displayName:(D)->String?,
        documentType:(D)->String?,rename:(D,String)->D?):String {
        fun name(u:D)=runCatching{displayName(u)}.getOrNull()
        val before=name(uri) ?: return "MIDI saved. Provider did not report its filename; check it ends in .mid."
        fun success(u:D,name:String,wasRenamed:Boolean):String {
            val type=runCatching{documentType(u)}.getOrNull()
            return when {
                type!=null && !compatibleMime(type) ->
                    "MIDI saved with $type MIME. If import fails, export to Downloads."
                wasRenamed -> "MIDI exported as $name"
                else -> "MIDI exported"
            }
        }
        if(hasMidiExtension(before))return success(uri,before,false)
        val renamed=runCatching{rename(uri,correctedName(before,token))}.getOrNull()
        // renameDocument may return a *new* URI. Never write again via the stale URI.
        val actual=renamed?.let(::name)
        return if(renamed!=null && actual!=null && hasMidiExtension(actual)) success(renamed,actual,true)
        else "MIDI saved; filename could not be confirmed as .mid. Rename to .mid before import."
    }

    fun confirmName(context:Context,resolver:ContentResolver,uri:Uri,token:String):String =
        verifyWrittenDocument(uri,token,displayName={u->
            resolver.query(u,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if(it.moveToFirst())it.getString(0) else null
            }
        },documentType={u->resolver.getType(u)},rename={u,name->
            if(!DocumentsContract.isDocumentUri(context,u))null
            else {
                val supportsRename=resolver.query(u,arrayOf(DocumentsContract.Document.COLUMN_FLAGS),null,null,null)?.use {
                    it.moveToFirst() && (it.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_RENAME)!=0
                }==true
                if(supportsRename)DocumentsContract.renameDocument(resolver,u,name) else null
            }
        })
}
