package com.kaios.runner.runtime

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.util.Log
import android.widget.EditText
import android.widget.LinearLayout
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate

/**
 * Answers the prompts a page raises.
 *
 * GeckoView does not render `alert()`, `confirm()`, `<select>` dropdowns, HTTP auth
 * challenges or popup requests itself — it asks the embedder, and with no delegate every
 * one of them resolves to "dismissed". The page is not told anything failed; it simply
 * waits forever.
 *
 * This is why sign-in flows break in particular. A `<select>` is how Telegram asks for a
 * country code, `window.open()` is how most OAuth flows hand off to the identity provider,
 * and `confirm()` gates plenty of "continue" buttons. With nothing answering, the dropdown
 * does not open, the OAuth window never appears, and the form sits there.
 */
class RuntimePromptDelegate(
    /**
     * Application context. Used to build views and resolve content URIs — never to show a
     * dialog, which needs a window.
     */
    private val appContext: Context,
    /**
     * Resolves the Activity to draw dialogs on, or null while the runtime is parked in the
     * background with no host.
     *
     * This is a provider rather than a stored Context because the delegate is attached to the
     * [GeckoSession], which deliberately outlives its host Activity so background audio keeps
     * playing. Holding the Activity here would pin the destroyed window for as long as the
     * app stayed backgrounded.
     */
    private val hostProvider: () -> Context?,
    /**
     * Resolves the current file picker for `<input type="file">`. The hosting Activity
     * provides one since it needs an activity result; when it returns null, file prompts
     * are dismissed.
     *
     * This is a provider rather than the function itself because the Activity installs its
     * picker *after* the session is created — capturing the value at construction time would
     * pin null for the lifetime of the delegate and silently dismiss every file prompt.
     */
    private val filePickerProvider: () -> ((mimeTypes: Array<String>, allowMultiple: Boolean, callback: (Array<android.net.Uri>) -> Unit) -> Unit)? = { null },
) : PromptDelegate {

    /**
     * Context for building views and resolving content. Prefers the host Activity so dialogs
     * pick up its theme, and falls back to the application context so nothing throws when the
     * runtime is parked — [show] is what actually refuses to display in that case.
     */
    private val context: Context
        get() = hostProvider() ?: appContext

    override fun onAlertPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.AlertPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        show(
            builder()
                .setTitle(prompt.title ?: "")
                .setMessage(prompt.message ?: "")
                .setPositiveButton(android.R.string.ok) { _, _ -> result.complete(prompt.dismiss()) }
                .setOnCancelListener { result.complete(prompt.dismiss()) },
            onUnavailable = { result.complete(prompt.dismiss()) }
        )
        return result
    }

    override fun onButtonPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.ButtonPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        show(
            builder()
                .setTitle(prompt.title ?: "")
                .setMessage(prompt.message ?: "")
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    result.complete(prompt.confirm(PromptDelegate.ButtonPrompt.Type.POSITIVE))
                }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    result.complete(prompt.confirm(PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                }
                .setOnCancelListener { result.complete(prompt.dismiss()) },
            onUnavailable = { result.complete(prompt.dismiss()) }
        )
        return result
    }

    override fun onTextPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.TextPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        val input = EditText(context).apply { setText(prompt.defaultValue ?: "") }
        show(
            builder()
                .setTitle(prompt.title ?: "")
                .setMessage(prompt.message ?: "")
                .setView(pad(input))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    result.complete(prompt.confirm(input.text.toString()))
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result.complete(prompt.dismiss()) }
                .setOnCancelListener { result.complete(prompt.dismiss()) },
            onUnavailable = { result.complete(prompt.dismiss()) }
        )
        return result
    }

    /**
     * `<select>` elements. A country-code picker is a choice prompt, so without this the
     * control appears inert — which is where several sign-in forms stop.
     */
    override fun onChoicePrompt(
        session: GeckoSession,
        prompt: PromptDelegate.ChoicePrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        // Nested option groups are flattened; a KaiOS-sized screen has no room for a tree,
        // and the ids stay valid either way.
        val flat = mutableListOf<PromptDelegate.ChoicePrompt.Choice>()
        fun collect(choices: Array<PromptDelegate.ChoicePrompt.Choice>?) {
            choices?.forEach { choice ->
                if (choice.items != null && choice.items!!.isNotEmpty()) collect(choice.items)
                else if (!choice.separator) flat += choice
            }
        }
        collect(prompt.choices)

        if (flat.isEmpty()) {
            result.complete(prompt.dismiss())
            return result
        }

        val labels = flat.map { it.label ?: it.id ?: "" }.toTypedArray()
        val dialog = builder().setTitle(prompt.title ?: prompt.message ?: "")

        when (prompt.type) {
            PromptDelegate.ChoicePrompt.Type.MULTIPLE -> {
                val checked = BooleanArray(flat.size) { flat[it].selected }
                dialog.setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                dialog.setPositiveButton(android.R.string.ok) { _, _ ->
                    val ids = flat.filterIndexed { index, _ -> checked[index] }
                        .mapNotNull { it.id }
                        .toTypedArray()
                    result.complete(prompt.confirm(ids))
                }
                dialog.setNegativeButton(android.R.string.cancel) { _, _ ->
                    result.complete(prompt.dismiss())
                }
            }
            else -> {
                val selected = flat.indexOfFirst { it.selected }.coerceAtLeast(0)
                dialog.setSingleChoiceItems(labels, selected) { d, which ->
                    result.complete(prompt.confirm(flat[which]))
                    d.dismiss()
                }
                dialog.setNegativeButton(android.R.string.cancel) { _, _ ->
                    result.complete(prompt.dismiss())
                }
            }
        }
        dialog.setOnCancelListener { result.complete(prompt.dismiss()) }
        show(dialog, onUnavailable = { result.complete(prompt.dismiss()) })
        return result
    }

    /**
     * `window.open()`. Most OAuth hand-offs open the identity provider in a new window;
     * GeckoView blocks popups unless the embedder allows them, so the sign-in window never
     * appears and the page waits on a handle it will never get.
     *
     * The runtime loads new-window targets in the current session (see
     * `NavigationDelegate.onLoadRequest`), so allowing this shows the provider full-screen
     * and Back returns to the site.
     */
    override fun onPopupPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.PopupPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        Log.d(TAG, "Allowing popup: ${prompt.targetUri}")
        return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))
    }

    override fun onAuthPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.AuthPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        val onlyPassword = (prompt.authOptions.flags and
            PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) != 0

        val username = EditText(context).apply {
            hint = "Username"
            setText(prompt.authOptions.username ?: "")
        }
        val password = EditText(context).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prompt.authOptions.password ?: "")
        }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (!onlyPassword) addView(username)
            addView(password)
        }

        show(
            builder()
                .setTitle(prompt.title ?: "Sign in")
                .setMessage(prompt.message ?: "")
                .setView(pad(layout))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    result.complete(
                        if (onlyPassword) prompt.confirm(password.text.toString())
                        else prompt.confirm(username.text.toString(), password.text.toString())
                    )
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result.complete(prompt.dismiss()) }
                .setOnCancelListener { result.complete(prompt.dismiss()) },
            onUnavailable = { result.complete(prompt.dismiss()) }
        )
        return result
    }

    override fun onBeforeUnloadPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.BeforeUnloadPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        show(
            builder()
                .setTitle("Leave this page?")
                .setMessage("Changes you made may not be saved.")
                .setPositiveButton("Leave") { _, _ -> result.complete(prompt.confirm(AllowOrDeny.ALLOW)) }
                .setNegativeButton("Stay") { _, _ -> result.complete(prompt.confirm(AllowOrDeny.DENY)) }
                .setOnCancelListener { result.complete(prompt.confirm(AllowOrDeny.DENY)) },
            onUnavailable = { result.complete(prompt.confirm(AllowOrDeny.ALLOW)) }
        )
        return result
    }

    override fun onRepostConfirmPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.RepostConfirmPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        show(
            builder()
                .setTitle("Resend information?")
                .setMessage("To reload this page the form data must be sent again.")
                .setPositiveButton("Resend") { _, _ -> result.complete(prompt.confirm(AllowOrDeny.ALLOW)) }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    result.complete(prompt.confirm(AllowOrDeny.DENY))
                }
                .setOnCancelListener { result.complete(prompt.confirm(AllowOrDeny.DENY)) },
            onUnavailable = { result.complete(prompt.confirm(AllowOrDeny.DENY)) }
        )
        return result
    }

    /** `<input type="file">`, used by avatar and attachment pickers. */
    override fun onFilePrompt(
        session: GeckoSession,
        prompt: PromptDelegate.FilePrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val picker = filePickerProvider() ?: return GeckoResult.fromValue(prompt.dismiss())
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        val multiple = prompt.type == PromptDelegate.FilePrompt.Type.MULTIPLE
        val mimeTypes = prompt.mimeTypes?.filterNotNull()?.toTypedArray() ?: arrayOf("*/*")

        picker(mimeTypes, multiple) { uris ->
            if (uris.isEmpty()) {
                result.complete(prompt.dismiss())
            } else if (multiple) {
                result.complete(prompt.confirm(context, uris))
            } else {
                result.complete(prompt.confirm(context, uris[0]))
            }
        }
        return result
    }

    private fun builder(): AlertDialog.Builder = AlertDialog.Builder(context).setCancelable(true)

    private fun pad(view: android.view.View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val margin = (16 * context.resources.displayMetrics.density).toInt()
        setPadding(margin, margin / 2, margin, 0)
        addView(view)
    }

    /**
     * Shows a dialog, falling back when there is no window to attach to — a prompt raised
     * while the activity is finishing would otherwise throw and leave Gecko waiting on a
     * result that never arrives.
     */
    private fun show(builder: AlertDialog.Builder, onUnavailable: () -> Unit) {
        // Checks the host directly rather than the `context` accessor, which falls back to
        // the application context and would never cast to an Activity.
        val activity = hostProvider() as? android.app.Activity
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            onUnavailable()
            return
        }
        runCatching { builder.show() }.onFailure {
            Log.w(TAG, "Could not show prompt", it)
            onUnavailable()
        }
    }

    private companion object {
        const val TAG = "RuntimePromptDelegate"
    }
}
