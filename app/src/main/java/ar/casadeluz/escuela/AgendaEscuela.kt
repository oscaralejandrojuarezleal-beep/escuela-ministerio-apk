package ar.casadeluz.escuela

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Agenda de la Escuela con la app cerrada (sin Firebase, lo arma el propio celular):
 *  - Todas las mañanas (7:00): aviso con lo que hay HOY en la Agenda (clases, reuniones, eventos).
 *  - En el mismo momento pone al día el calendario "Escuela de Ministerio" (si la persona lo activó).
 * La clave de la Agenda la pasa la app web al abrir la Agenda (window.ESCAndroid.agendaRegistrar).
 * Android puede correr la hora unos minutos para ahorrar batería.
 */
object AgendaEscuela {

    private const val TRABAJO = "escuela_agenda_manana"
    private const val P_CLAVE = "agenda_clave"
    private const val P_AVISO_DIA = "agenda_aviso_dia"
    private val ZONA: TimeZone = TimeZone.getTimeZone("America/Argentina/Buenos_Aires")

    fun clave(ctx: Context): String =
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getString(P_CLAVE, "") ?: ""

    /** Devuelve true si es la primera vez que se registra (para ofrecer el calendario). */
    fun registrar(ctx: Context, clave: String): Boolean {
        val k = clave.trim()
        if (k.isEmpty()) return false
        val p = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
        val primera = (p.getString(P_CLAVE, "") ?: "").isEmpty()
        if (p.getString(P_CLAVE, "") != k) p.edit().putString(P_CLAVE, k).apply()
        programar(ctx)
        return primera
    }

    fun programar(ctx: Context) {
        if (clave(ctx).isEmpty()) return
        val ahora = Calendar.getInstance(ZONA)
        val objetivo = (ahora.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 7)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            if (before(ahora)) add(Calendar.DAY_OF_MONTH, 1)
        }
        val pedido = PeriodicWorkRequestBuilder<AgendaEscuelaWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(objetivo.timeInMillis - ahora.timeInMillis, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(TRABAJO, ExistingPeriodicWorkPolicy.KEEP, pedido)
    }

    private fun dia(c: Calendar): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = ZONA }.format(c.time)

    /** Agenda de una semana atrás a 4 meses adelante, o null si no hay clave o falla. */
    fun pedirEventos(ctx: Context): JSONArray? {
        val k = clave(ctx)
        if (k.isEmpty()) return null
        val desde = Calendar.getInstance(ZONA).apply { add(Calendar.DAY_OF_MONTH, -7) }
        val hasta = Calendar.getInstance(ZONA).apply { add(Calendar.DAY_OF_MONTH, 120) }
        val args = JSONArray().put(k).put(dia(desde)).put(dia(hasta)).put(false).put("")
        val pedido = JSONObject().put("fn", "betaListarAgenda").put("args", args).toString()
        val resp = JSONObject(Red.post(Config.API_URL, pedido))
        if (!resp.optBoolean("ok")) {
            // La clave cambió o ya no vale: se deja de preguntar hasta que se vuelva a abrir la Agenda.
            if (Regex("autoriz|clave|acceso", RegexOption.IGNORE_CASE).containsMatchIn(resp.optString("error"))) {
                ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().remove(P_CLAVE).apply()
            }
            return null
        }
        return resp.optJSONObject("r")?.optJSONArray("eventos")
    }

    /** Aviso de la mañana con lo de hoy (una sola vez por día). */
    fun avisarHoy(ctx: Context, eventos: JSONArray) {
        val p = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
        val hoy = dia(Calendar.getInstance(ZONA))
        if (p.getString(P_AVISO_DIA, "") == hoy) return
        val lineas = mutableListOf<String>()
        for (i in 0 until eventos.length()) {
            val e = eventos.optJSONObject(i) ?: continue
            val inicio = e.optString("inicio")
            if (!inicio.startsWith(hoy)) continue
            if (e.optString("estado").uppercase() == "CANCELADO" || e.optBoolean("anulada")) continue
            val hora = if (inicio.length >= 16) inicio.substring(11, 16) + " · " else ""
            val lugar = e.optString("lugar").let { if (it.isNotBlank()) " (" + it + ")" else "" }
            lineas.add(hora + e.optString("titulo", "Agenda") + lugar)
        }
        p.edit().putString(P_AVISO_DIA, hoy).apply()
        if (lineas.isEmpty()) return
        val titulo = if (lineas.size == 1) "📅 Hoy en la Escuela" else "📅 Hoy en la Escuela (" + lineas.size + ")"
        Notificaciones.mostrar(ctx, titulo, lineas.sorted().joinToString("\n"), ("agenda" + hoy).hashCode())
    }
}

class AgendaEscuelaWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result = try {
        val eventos = AgendaEscuela.pedirEventos(applicationContext)
        if (eventos != null) {
            if (Calendario.activo(applicationContext) && Calendario.permisoOk(applicationContext)) {
                try { Calendario.sincronizar(applicationContext, eventos) } catch (e: Exception) { }
            }
            AgendaEscuela.avisarHoy(applicationContext, eventos)
        }
        Result.success()
    } catch (e: Exception) {
        Result.retry()
    }
}
