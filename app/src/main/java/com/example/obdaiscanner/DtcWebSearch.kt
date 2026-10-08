package com.example.obdaiscanner

import android.content.Context
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * Поиск расшифровки DTC в браузере: машина, код, название и уточнения по ЭБУ.
 * VIN в запрос не входит.
 */
object DtcWebSearch {

    private val CODE = Regex("""\b[PCBU][0-9A-F]{4}\b""", RegexOption.IGNORE_CASE)

    data class Parts(
        val make: String = "",
        val model: String = "",
        val year: String = "",
        val displacementL: String = "",
        val fuelType: String = "",
        val brandTitle: String = "",
        val ecuLabel: String = "",
        val profileLabel: String = ""
    )

    fun parts(context: Context): Parts {
        val vehicle = VehicleProfiles.active(context)
        val brand = BrandCatalog.byId(context, ObdSession.brandId)?.title.orEmpty()
        return Parts(
            make = vehicle.make,
            model = vehicle.model,
            year = vehicle.year,
            displacementL = vehicle.displacementL,
            fuelType = vehicle.fuelType,
            brandTitle = brand,
            ecuLabel = ObdSession.ecuLabel,
            profileLabel = ObdSession.profileLabel
        )
    }

    fun query(parts: Parts, code: String, title: String?): String = buildString {
        val make = parts.make.trim()
        val model = parts.model.trim()
        appendPiece(make)
        appendPiece(model)
        if (make.isEmpty()) appendPiece(parts.brandTitle.trim())
        appendPiece(parts.year.trim())
        val disp = parts.displacementL.trim()
        if (disp.isNotEmpty()) {
            appendPiece(disp)
            if (!disp.contains("л", ignoreCase = true)) append(" л")
        }
        when (VehicleProfile.normalizeFuelType(parts.fuelType)) {
            VehicleProfile.FUEL_PETROL -> appendPiece("бензин")
            VehicleProfile.FUEL_DIESEL -> appendPiece("дизель")
        }
        appendPiece(useful(parts.ecuLabel))
        appendPiece(useful(parts.profileLabel))
        appendPiece(code.trim().uppercase())
        val name = title?.trim().orEmpty()
        if (name.isNotEmpty() && name != LocalDiagnosticModel.UNKNOWN_DTC_TITLE) {
            appendPiece(name)
        }
    }

    fun open(context: Context, code: String, title: String?) {
        val q = query(parts(context), code, title)
        AppGuide.openUrl(context, "https://www.google.com/search?q=" + Uri.encode(q))
    }

    /** Делает коды в тексте ссылками. Текст без кодов остаётся обычным. */
    fun bind(tv: TextView, text: CharSequence, titleOf: (String) -> String) {
        val raw = text.toString()
        val hits = CODE.findAll(raw).toList()
        if (hits.isEmpty()) {
            tv.text = text
            tv.movementMethod = null
            return
        }
        val spannable = SpannableString(raw)
        val linkColor = ContextCompat.getColor(tv.context, R.color.obd_dtc_code)
        hits.forEach { hit ->
            val code = hit.value.uppercase()
            spannable.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        open(widget.context, code, titleOf(code))
                    }

                    override fun updateDrawState(ds: TextPaint) {
                        ds.color = linkColor
                        ds.isUnderlineText = true
                    }
                },
                hit.range.first,
                hit.range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        tv.text = spannable
        tv.movementMethod = LinkMovementMethod.getInstance()
        tv.linksClickable = true
    }

    private fun StringBuilder.appendPiece(piece: String) {
        if (piece.isEmpty()) return
        if (isNotEmpty()) append(' ')
        append(piece)
    }

    private fun useful(value: String): String {
        val t = value.trim()
        return if (t.isEmpty() || t == "—") "" else t
    }
}
