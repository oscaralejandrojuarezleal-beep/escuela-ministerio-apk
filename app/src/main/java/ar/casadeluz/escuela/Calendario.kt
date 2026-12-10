package ar.casadeluz.escuela

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.util.Calendar
import java.util.TimeZone

/**
 * Calendario "Escuela de Ministerio" dentro del calendario del celular (Google Calendar lo muestra igual).
 * Copia la Agenda de la app (reuniones, clases, eventos...), con aviso 1 hora antes.
 * Es un calendario aparte: se puede ocultar o borrar sin tocar los eventos propios de cada uno.
 * Se mantiene solo: lo que se mueve o se cancela en la Agenda se actualiza o se borra acá.
 */
object Calendario {

    private const val CUENTA = "Escuela de Ministerio"
    private const val PREF_ACTIVO = "calendario_activo"
    private const val PREF_OFRECIDO = "calendario_ofrecido"

    fun permisoOk(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun activo(ctx: Context): Boolean =
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ACTIVO, false)

    fun marcarActivo(ctx: Context, si: Boolean) {
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_ACTIVO, si).apply()
    }

    /** true sólo la primera vez: para ofrecer el calendario una única vez. */
    fun ofrecerUnaVez(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(PREF_OFRECIDO, false)) return false
        p.edit().putBoolean(PREF_OFRECIDO, true).apply()
        return true
    }

    private fun comoAdaptador(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, CUENTA)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    private fun idCalendario(ctx: Context, crear: Boolean): Long? {
        val cr = ctx.contentResolver
        cr.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.ACCOUNT_NAME}=? AND ${CalendarContract.Calendars.ACCOUNT_TYPE}=?",
            arrayOf(CUENTA, CalendarContract.ACCOUNT_TYPE_LOCAL),
            null
        )?.use { c -> if (c.moveToFirst()) return c.getLong(0) }
        if (!crear) return null
        val v = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, CUENTA)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, CUENTA)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CUENTA)
            put(CalendarContract.Calendars.CALENDAR_COLOR, Color.parseColor("#0C2866"))
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, CUENTA)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().id)
        }
        val uri = cr.insert(comoAdaptador(CalendarContract.Calendars.CONTENT_URI), v) ?: return null
        return uri.lastPathSegment?.toLongOrNull()
    }

    /** Borra el calendario "Escuela de Ministerio" con todos sus eventos. */
    fun quitar(ctx: Context) {
        marcarActivo(ctx, false)
        if (!permisoOk(ctx)) return
        val id = idCalendario(ctx, false) ?: return
        ctx.contentResolver.delete(
            comoAdaptador(CalendarContract.Calendars.CONTENT_URI),
            "${CalendarContract.Calendars._ID}=?",
            arrayOf(id.toString())
        )
    }

    /** "2026-12-09T19:30" (hora de Argentina, como la manda la Agenda) → milisegundos. */
    fun milis(fechaHora: String): Long? = try {
        val f = fechaHora.substring(0, 10).split("-").map { it.toInt() }
        val h = if (fechaHora.length >= 16) fechaHora.substring(11, 16).split(":").map { it.toInt() } else listOf(0, 0)
        Calendar.getInstance(TimeZone.getTimeZone("America/Argentina/Buenos_Aires")).apply {
            clear()
            set(f[0], f[1] - 1, f[2], h[0], h[1], 0)
        }.timeInMillis
    } catch (e: Exception) {
        null
    }

    /**
     * Deja el calendario igual a la Agenda: agrega lo nuevo, actualiza lo cambiado
     * y borra lo que ya no está (por ejemplo, un evento cancelado). Devuelve cuántos quedaron.
     */
    fun sincronizar(ctx: Context, eventos: JSONArray): Int {
        if (!permisoOk(ctx)) return -1
        val cal = idCalendario(ctx, true) ?: return -1
        val cr = ctx.contentResolver
        val existentes = HashMap<String, Long>()
        cr.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID, CalendarContract.Events.SYNC_DATA1),
            "${CalendarContract.Events.CALENDAR_ID}=?",
            arrayOf(cal.toString()),
            null
        )?.use { c ->
            while (c.moveToNext()) {
                val uid = c.getString(1) ?: ""
                if (uid.isNotBlank()) existentes[uid] = c.getLong(0)
            }
        }
        val vistos = HashSet<String>()
        val uriEventos = comoAdaptador(CalendarContract.Events.CONTENT_URI)
        for (i in 0 until eventos.length()) {
            val e = eventos.optJSONObject(i) ?: continue
            val uid = e.optString("id")
            if (uid.isBlank() || e.optString("estado").uppercase() == "CANCELADO" || e.optBoolean("anulada")) continue
            val ini = milis(e.optString("inicio")) ?: continue
            var fin = milis(e.optString("fin")) ?: (ini + 2 * 60 * 60 * 1000L)
            if (fin <= ini) fin = ini + 60 * 60 * 1000L
            if (!vistos.add(uid)) continue
            val descripcion = listOf(e.optString("descripcion"), e.optString("categoria"), "Escuela de Ministerio")
                .filter { it.isNotBlank() }.joinToString("\n\n")
            val v = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, cal)
                put(CalendarContract.Events.TITLE, e.optString("titulo", "Agenda"))
                put(CalendarContract.Events.EVENT_LOCATION, e.optString("lugar"))
                put(CalendarContract.Events.DESCRIPTION, descripcion)
                put(CalendarContract.Events.SYNC_DATA1, uid)
                put(CalendarContract.Events.DTSTART, ini)
                put(CalendarContract.Events.DTEND, fin)
                put(CalendarContract.Events.EVENT_TIMEZONE, "America/Argentina/Buenos_Aires")
                put(CalendarContract.Events.ALL_DAY, 0)
                put(CalendarContract.Events.HAS_ALARM, 1)
            }
            val id = existentes[uid]
            val eventoId: Long? = if (id != null) {
                cr.update(uriEventos, v, "${CalendarContract.Events._ID}=?", arrayOf(id.toString()))
                id
            } else {
                cr.insert(uriEventos, v)?.lastPathSegment?.toLongOrNull()
            }
            if (eventoId != null) {
                cr.delete(CalendarContract.Reminders.CONTENT_URI, "${CalendarContract.Reminders.EVENT_ID}=?", arrayOf(eventoId.toString()))
                cr.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                    put(CalendarContract.Reminders.EVENT_ID, eventoId)
                    put(CalendarContract.Reminders.MINUTES, 60)
                    put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                })
            }
        }
        for ((uid, id) in existentes) {
            if (uid !in vistos) cr.delete(uriEventos, "${CalendarContract.Events._ID}=?", arrayOf(id.toString()))
        }
        return vistos.size
    }
}
