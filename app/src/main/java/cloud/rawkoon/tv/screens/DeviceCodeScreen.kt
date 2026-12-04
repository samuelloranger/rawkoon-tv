package cloud.rawkoon.tv.screens

import android.view.View
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.data.Profile
import cloud.rawkoon.tv.rawkoon.DeviceCode
import cloud.rawkoon.tv.rawkoon.DeviceCodeFlow
import cloud.rawkoon.tv.rawkoon.RawkoonClient
import cloud.rawkoon.tv.rawkoon.signInMessage
import cloud.rawkoon.tv.ui.DeviceCodePanel
import cloud.rawkoon.tv.ui.PillButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * A form that signs in with a device code: the [panel] shows the code, [runFlow] runs the flow
 * and hands the token to the screen, and a failure puts its message under the code with [retry].
 * The screen adds the views and decides what the token is for.
 */
abstract class DeviceCodeScreen(
    activity: MainActivity,
    title: String,
    hint: String,
    replaces: Profile? = null,
) : FormScreen(activity, title, hint, replaces) {
    protected val panel = DeviceCodePanel(context)
    protected val retry = PillButton(context, string(R.string.try_again), primary = true).apply { visibility = View.GONE }
    private var job: Job? = null
    private var polling = false
    private var restart: (() -> Unit)? = null
    private var suspended = false

    /** The code on screen: a resume polls it again instead of asking for a new one. */
    private var device: DeviceCode? = null

    /**
     * Asks [client] for a code, shows it, and passes the approved token to [onToken]; a new run
     * replaces one under way. [fresh] false resumes an interrupted run on the code already shown.
     */
    protected fun runFlow(client: RawkoonClient, fresh: Boolean = true, onToken: suspend (String) -> Unit) {
        job?.cancel()
        if (fresh) device = null
        restart = { runFlow(client, fresh = false, onToken = onToken) }
        suspended = false
        retry.visibility = View.GONE
        status.text = ""
        val run = scope.launch {
            try {
                polling = true
                val token = try {
                    DeviceCodeFlow.run(client, { code -> device = code; panel.show(code) }, from = device)
                } finally {
                    // A cancelled older run unwinds late: it must not clear the flag of the run that replaced it
                    if (job === coroutineContext[Job]) polling = false
                }
                if (token == null) fail(string(R.string.error_denied)) else onToken(token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e.signInMessage(context))
            }
        }
        job = run
    }

    // A hidden or backgrounded screen must not keep asking for codes, or onboard behind another page
    private fun suspendFlow() {
        if (!polling) return
        job?.cancel()
        suspended = true
    }

    private fun resumeFlow() {
        if (suspended) restart?.invoke()
    }

    override fun onHidden() {
        super.onHidden()
        suspendFlow()
    }

    override fun onShown(first: Boolean) {
        super.onShown(first)
        if (!first) resumeFlow()
    }

    override fun onStop() = suspendFlow()

    override fun onResume() = resumeFlow()

    private fun fail(message: String) {
        status.text = message
        retry.visibility = View.VISIBLE
        retry.requestFocus()
    }
}
