package com.notdxbi.dxbi.tv.marquee

import com.nuvio.tv.R
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import coil3.asDrawable
import coil3.request.transformations
import com.notdxbi.dxbi.tv.BuildConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Profiles on screen, all stock dialogs: "Who's watching?" (the side menu's profile and the launch),
 * and Manage profiles (Settings and the picker): rename, add, remove and each profile's Trakt account.
 * Every change goes through [Household.changed], so a Marquee server passes it on to the other TVs.
 */
object ProfileUi {
    /** "Who's watching?": the stock list; a different profile reloads the screen for it. Manage profiles sits under it */
    fun picker(act: AppCompatActivity) {
        val names = listOf("") + Plugins.profiles
        val now = names.indexOf(Plugins.profile).coerceAtLeast(0)
        Trakt.refreshAvatars(names)
        AlertDialog.Builder(act)
            .setTitle("Who's watching?")
            .setSingleChoiceItems(rows(act, names, false), now) { d, i ->
                d.dismiss()
                if (names[i] != Plugins.profile) { Plugins.useProfile(names[i]); Session.addons = emptyList(); act.recreate() }
            }
            .setNeutralButton("Manage profiles") { _, _ -> manage(act) { act.recreate() } }
            .show()
    }

    /** One stock row per profile with its Trakt picture (a letter in a ring when it has none); [account] adds its Trakt name */
    private fun rows(act: AppCompatActivity, names: List<String>, account: Boolean): ArrayAdapter<String> {
        val size = (40 * act.resources.displayMetrics.density).toInt()
        val pad = (16 * act.resources.displayMetrics.density).toInt()
        val text = names.map { Plugins.profileLabel(it) + if (account) " · " + Trakt.userOf(it).ifEmpty { "no Trakt account" } else "" }
        return object : ArrayAdapter<String>(act, if (account) android.R.layout.simple_list_item_1 else android.R.layout.select_dialog_singlechoice, text) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).also { tv ->
                    val label = Plugins.profileLabel(names[position])
                    fun show(d: android.graphics.drawable.Drawable) { d.setBounds(0, 0, size, size); tv.setCompoundDrawablesRelative(d, null, tv.compoundDrawablesRelative[2], null) }
                    tv.compoundDrawablePadding = pad
                    tv.tag = label
                    avatar(act, names[position], size, { tv.tag == label }) { show(it) }
                }
        }
    }

    /** A profile's picture: the letter in a ring at once, then its Trakt picture (round) when it has one and [still] holds */
    private fun avatar(act: AppCompatActivity, name: String, size: Int, still: () -> Boolean, show: (android.graphics.drawable.Drawable) -> Unit) {
        val label = Plugins.profileLabel(name)
        show(LetterIcon(label, act))
        val url = Trakt.avatar(name)
        // debug: what the card or row shows, for tools/screens/tests/profile-picker.sh and profile-splash.sh
        if (BuildConfig.DEBUG) android.util.Log.i("MarqueeProfile", "avatar $label: ${if (url.isEmpty()) "letter" else "picture"}")
        if (url.isEmpty()) return
        coil3.SingletonImageLoader.get(act).enqueue(coil3.request.ImageRequest.Builder(act).data(url).size(size)
            .transformations(coil3.transform.CircleCropTransformation())
            .target(onSuccess = { img -> if (still()) show(img.asDrawable(act.resources)) }).build())
    }

    /**
     * The profile cards along the bottom of the splash (Bikram, 2026-12-02): one card per profile, its picture
     * (or letter) and name, then Manage profiles. The remote starts on [current]; OK on a card calls [pick].
     */
    fun splashCards(act: AppCompatActivity, current: String, pick: (String) -> Unit, manage: () -> Unit): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER
        val names = listOf("") + Plugins.profiles
        Trakt.refreshAvatars(names)
        val size = act.dp(72)
        fun card(name: String, face: View, onOk: () -> Unit) = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(14), dp(12), dp(12))
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), round(Ui.SURFACE_2, 12, act, 2, android.graphics.Color.WHITE))
                addState(intArrayOf(), round(Ui.SURFACE, 12, act))
            }
            addView(face, LinearLayout.LayoutParams(size, size))
            addView(act.label(name, 16f, bold = true).apply { gravity = android.view.Gravity.CENTER },
                LinearLayout.LayoutParams(dp(120), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            contentDescription = name
            focusGrow()
            // the remote is on a card from the start, even if the TV is still in touch mode
            isFocusableInTouchMode = true
            setOnClickListener { onOk() }
        }
        for (n in names) {
            val face = android.widget.ImageView(act)
            val label = Plugins.profileLabel(n)
            avatar(act, n, size, { true }) { face.setImageDrawable(it) }
            val c = card(label, face) { pick(n) }
            c.tag = n
            addView(c, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12); marginEnd = dp(12) })
        }
        val gear = android.widget.ImageView(act).apply {
            setImageDrawable(icon(act, com.nuvio.tv.R.drawable.ic_mq_settings))
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(16), dp(16), dp(16), dp(16))
            imageTintList = android.content.res.ColorStateList.valueOf(Ui.TEXT)
        }
        addView(card("Manage profiles", gear) { manage() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12); marginEnd = dp(12) })
        // the remote starts on the profile in use
        val start = (0 until childCount).map { getChildAt(it) }.firstOrNull { it.tag == current } ?: getChildAt(0)
        post { start.requestFocus() }
    }

    /** Manage profiles: the list, then Add; [done] runs when it closes, for the screen to repaint */
    fun manage(act: AppCompatActivity, done0: () -> Unit = {}) {
        val done = { (act as? PageActivity)?.refreshMenu(); done0() }
        val names = listOf("") + Plugins.profiles
        Trakt.refreshAvatars(names)
        AlertDialog.Builder(act)
            .setTitle("Manage profiles")
            .setAdapter(rows(act, names, true)) { _, i -> one(act, names[i], done) }
            .setPositiveButton("Add profile") { _, _ -> add(act, done) }
            .setNegativeButton("Close") { _, _ -> done() }
            .setOnCancelListener { done() }
            .show()
    }

    /** One profile: rename, its Trakt account, remove (never the main one) */
    private fun one(act: AppCompatActivity, name: String, done: () -> Unit) {
        val signed = Trakt.userOf(name).isNotEmpty()
        val items = listOfNotNull("Rename", if (!Trakt.available) null else if (signed) "Disconnect Trakt (${Trakt.userOf(name)})" else "Connect Trakt",
            if (name.isEmpty()) null else "Remove profile")
        AlertDialog.Builder(act)
            .setTitle(Plugins.profileLabel(name))
            .setItems(items.toTypedArray()) { _, i ->
                when (items[i]) {
                    "Rename" -> rename(act, name, done)
                    "Connect Trakt" -> connect(act, name, done)
                    "Remove profile" -> remove(act, name, done)
                    else -> { Trakt.signOut(name); Trakt.avatarGone(name); manage(act, done) }
                }
            }
            .setNegativeButton("Back") { _, _ -> manage(act, done) }
            .setOnCancelListener { manage(act, done) }
            .show()
    }

    private fun field(act: AppCompatActivity, value: String, hint: String) = EditText(act).apply {
        setText(value); this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE; isSingleLine = true; setSelectAllOnFocus(true)
    }

    private fun box(act: AppCompatActivity, f: EditText) = LinearLayout(act).apply {
        val d = act.resources.displayMetrics.density
        setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0); addView(f)
    }

    private fun add(act: AppCompatActivity, done: () -> Unit) {
        val f = field(act, "", "Name (letters, digits and dashes)")
        AlertDialog.Builder(act).setTitle("Add profile").setView(box(act, f))
            .setPositiveButton("Add") { _, _ ->
                val n = Plugins.profileName(f.text.toString())
                if (n.isEmpty() || n in Plugins.profiles) Toast.makeText(act, "Pick a name that isn't taken", Toast.LENGTH_SHORT).show()
                else { Prefs.setSet("profiles", Prefs.set("profiles") + n); Household.changed() }
                manage(act, done)
            }
            .setNegativeButton("Cancel") { _, _ -> manage(act, done) }.setOnCancelListener { manage(act, done) }.show()
    }

    private fun rename(act: AppCompatActivity, name: String, done: () -> Unit) {
        val f = field(act, if (name.isEmpty()) Plugins.mainName else Plugins.profileLabel(name), if (name.isEmpty()) "Name (empty: Main)" else "Name")
        AlertDialog.Builder(act).setTitle("Rename").setView(box(act, f))
            .setPositiveButton("Save") { _, _ ->
                if (name.isEmpty()) Plugins.mainName = f.text.toString()
                else {
                    // only the shown name changes: the key stays, so Trakt, spots and settings stay with it
                    val l = f.text.toString().trim().take(32)
                    if (l.isNotEmpty() && l != Plugins.profileLabel(name)) { Prefs.setText("profile_label:$name", l); Household.changed() }
                }
                manage(act, done)
            }
            .setNegativeButton("Cancel") { _, _ -> manage(act, done) }.setOnCancelListener { manage(act, done) }.show()
    }

    private fun remove(act: AppCompatActivity, name: String, done: () -> Unit) {
        AlertDialog.Builder(act).setTitle("Remove ${Plugins.profileLabel(name)}?")
            .setMessage("Its Trakt sign-in on this TV goes too. Other TVs drop it on their next sync.")
            .setPositiveButton("Remove") { _, _ ->
                Trakt.signOut(name)
                Prefs.moveProfile(name, ""); Prefs.setText("profile_label:$name", "")
                Prefs.setSet("profiles", Prefs.set("profiles") - name)
                if (Plugins.profile == name) { Prefs.setText("profile", ""); Session.addons = emptyList() }
                Household.changed()
                manage(act, done)
            }
            .setNegativeButton("Cancel") { _, _ -> manage(act, done) }.setOnCancelListener { manage(act, done) }.show()
    }

    /** Trakt's device-code sign-in for [name]: a code to enter on a phone, checked until it is entered */
    private fun connect(act: AppCompatActivity, name: String, done: () -> Unit) {
        act.lifecycleScope.launch {
            val c = Trakt.startSignIn() ?: run { Toast.makeText(act, "Trakt didn't give a sign-in code. Check the Trakt app's Client ID.", Toast.LENGTH_LONG).show(); manage(act, done); return@launch }
            var job: Job? = null
            val d = AlertDialog.Builder(act).setTitle("Sign in to Trakt: ${Plugins.profileLabel(name)}")
                .setMessage("On your phone, open\n${c.url}\nand enter\n\n${c.user}")
                .setNegativeButton("Cancel", null)
                .setOnDismissListener { job?.cancel(); manage(act, done) }.show()
            job = act.lifecycleScope.launch {
                repeat(120) {
                    delay(c.intervalS * 1000L)
                    when (Trakt.pollSignIn(c, name)) {
                        "pending" -> {}
                        "done" -> { Toast.makeText(act, "Signed in", Toast.LENGTH_SHORT).show(); d.dismiss(); return@launch }
                        else -> { Toast.makeText(act, "The code ran out. Try again.", Toast.LENGTH_LONG).show(); d.dismiss(); return@launch }
                    }
                }
                d.dismiss()
            }
        }
    }
}
