package com.example.boundarychecker

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.card.MaterialCardView

/** Offline UK drone / land-access quick reference shown in scrollable cards. */
object GuideDialog {

    fun show(context: Context) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }

        addCard(
            context, container,
            "Sub-250g (A1) vs A2 CofC vs A3",
            "• Maximum height 120 m (400 ft) above the surface.\n" +
                "• Keep the aircraft in visual line of sight (VLOS) at all times.\n" +
                "• Sub-250g (A1): may fly over uninvolved people, but never over crowds.\n" +
                "• A2 CofC: keep at least 50 m horizontally from uninvolved people.\n" +
                "• A3: fly at least 150 m from residential, commercial, industrial and " +
                "recreational areas, and at least 50 m from uninvolved people."
        )
        addCard(
            context, container,
            "TOAL land rights vs airspace control",
            "Landowners and councils control physical take-off and landing (TOAL) " +
                "from their land. Only the CAA / NATS regulates the UK airspace above. " +
                "Airspace permission does not grant permission to stand or launch on " +
                "private land, and land access does not clear controlled airspace."
        )
        addCard(
            context, container,
            "Map layers explained",
            "• Registered Freehold — HM Land Registry title. Includes council-owned " +
                "verges and land crossed by rights of way; a title does not prove public " +
                "access.\n" +
                "• Adopted Highway — public roads and pavements maintained at public " +
                "expense. Verify status on FindMyStreet.\n" +
                "• Unadopted Estate Roads — often private roads on industrial estates; " +
                "do not assume a right to stop or launch.\n" +
                "• Public Rights of Way — a legal right to pass and repass on foot / " +
                "horse / vehicle according to type. Loitering or setting up equipment " +
                "can still be disputed."
        )
        addCard(
            context, container,
            "Key legal reminders",
            "• Operator ID — required for the operator and must be labelled on the " +
                "aircraft.\n" +
                "• Flyer ID — required where the flight rules call for it; keep it " +
                "available on site.\n" +
                "• Air Navigation Order Article 241 — do not recklessly or negligently " +
                "endanger an aircraft, person or property.\n" +
                "• Check live NOTAMs before every flight, and verify with Drone Scene " +
                "and the landowner."
        )
        addCard(
            context, container,
            "Before you launch",
            "Confirm TOAL permission, airspace and NOTAMs, weather and daylight, " +
                "and a safe emergency landing area. This app is an aid, not a legal " +
                "authorisation to fly."
        )

        AlertDialog.Builder(context)
            .setTitle("UK Drone & Access Guide")
            .setView(ScrollView(context).apply { addView(container) })
            .setPositiveButton("Close", null)
            .show()
    }

    private fun addCard(
        context: Context,
        parent: LinearLayout,
        title: String,
        body: String
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val text = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        text.addView(TextView(context).apply {
            this.text = title
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        })
        text.addView(TextView(context).apply {
            this.text = body
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(6), 0, 0)
        })

        val card = MaterialCardView(context).apply {
            radius = dp(12).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(Color.parseColor("#2B2B2B"))
            setContentPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            addView(text)
        }
        parent.addView(card)
    }
}
