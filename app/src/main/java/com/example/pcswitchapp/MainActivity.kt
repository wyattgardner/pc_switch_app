package com.example.pcswitchapp

import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Button
import android.widget.Toast
import androidx.core.app.ActivityCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket
import android.Manifest
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.TextView
import android.widget.ToggleButton
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.net.InetSocketAddress
import kotlin.math.max

private const val INTERNET_PERMISSION_CODE = 1001
private const val MAX_PROFILES = 99
// How long a toast stays up before a queued one may cut it short
private const val MIN_TOAST_MILLIS = 500L
// The toast window stays attached after cancel(). Adding the next one before that finishes
// throws BadTokenException inside ToastPresenter and the message is lost.
private const val TOAST_GAP_MILLIS = 500L
// Roughly how long Toast.LENGTH_SHORT stays up. Past this there is nothing on screen to replace,
// so a result can be shown straight away instead of waiting its turn behind a toast that is gone.
private const val TOAST_VISIBLE_MILLIS = 2000L
// Each connect attempt, in order. Over a tailnet the first packet after the phone has been idle can
// sit behind a WireGuard handshake or Android waking the Tailscale service, which outlasted the old
// single 3 s attempt; those requests never reached the proxy at all. Retrying is safe because
// nothing is sent until a connect succeeds, so a retry can never press the button twice.
private val CONNECT_ATTEMPTS_MILLIS = intArrayOf(3000, 5000)
// The board answers before it touches the relay, so this only ever covers the round trip
private const val READ_TIMEOUT_MILLIS = 2000
// Everything after the first reply waits on the relay: a queued command starts once the one ahead
// lets go (a force shutdown holds it 7 s, then 1 s of gap), and done comes once ours lets go
private const val FOLLOW_TIMEOUT_MILLIS = 30000
// How often the board status line asks the board to answer while the app is in front. Doubles as
// keeping the tailnet path awake, so the first tap does not pay for waking it.
private const val PROBE_INTERVAL_MILLIS = 10000L
// How faded an action button goes while its command is in flight
private const val HALF_TONE_ALPHA = 0.5f

// What an action button is currently doing, which is also what colour it wears
private enum class ButtonState { IDLE, PENDING, QUEUED, RUNNING }

fun createJsonPacket(message : String ) : String
{
    val jsonData = JSONObject()
    jsonData.put("request", message)
    return jsonData.toString()
}

// Connects with CONNECT_ATTEMPTS_MILLIS, a fresh socket per attempt since a failed connect leaves
// a socket unusable. Only a dead path is retried, a refusal means the host is up and will not change.
fun connectSocket(IP_address : String, port : Int) : Socket
{
    var last : Exception? = null

    for (timeout in CONNECT_ATTEMPTS_MILLIS)
    {
        val socket = Socket()
        try
        {
            socket.connect(InetSocketAddress(IP_address, port), timeout)
            return socket
        }
        catch (e: java.net.SocketTimeoutException)
        {
            println("Connect attempt timed out after $timeout ms")
            last = e
        }
        catch (e: java.net.NoRouteToHostException)
        {
            println("No route on connect attempt: ${e.message}")
            last = e
        }
        catch (e: java.net.ConnectException)
        {
            val unreachable = e.message?.contains("EHOSTUNREACH") == true ||
                              e.message?.contains("ENETUNREACH") == true
            if (!unreachable)
            {
                socket.close()
                throw e
            }
            println("Unreachable on connect attempt: ${e.message}")
            last = e
        }
        socket.close()
    }

    throw last ?: java.net.SocketTimeoutException("connect")
}

// onUpdate reports a command's progress, possibly several times:
//   "queued"  the board took it but another command holds the relay
//   "started" the relay is moving now (ack, or running after queued)
//   "done"    the relay has let go, the last update for a command that ran
// or once with why it failed: "refused", "timeout", "noreply", "full", "error", "reset", "lost".
// Boards older than the done notice close after ack or running, which reads as done.
fun sendPackage(IP_address : String, port : Int, message : String, onUpdate: (String) -> Unit = { })
{
    Thread {
        val jsonPacket = createJsonPacket(message)

        var socket : Socket? = null
        var answered = false
        var started = false

        try
        {
            socket = connectSocket(IP_address, port)
            socket.soTimeout = READ_TIMEOUT_MILLIS

            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            writer.write(jsonPacket)
            writer.newLine()
            writer.flush()

            println("Sent successfully: $jsonPacket")

            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

            while (true)
            {
                val line = reader.readLine()

                if (line == null)
                {
                    // The board always answers before it touches the relay, so a silent close
                    // before any answer means the request did not land
                    if (!answered)
                    {
                        println("Closed without answering")
                        onUpdate("noreply")
                    }
                    else if (started)
                    {
                        onUpdate("done")
                    }
                    else
                    {
                        println("Board closed before the queued command ran")
                        onUpdate("lost")
                    }
                    break
                }

                answered = true
                socket.soTimeout = FOLLOW_TIMEOUT_MILLIS
                val status = JSONObject(line).optString("response")

                when (status)
                {
                    "queued" -> onUpdate("queued")
                    "ack", "running" ->
                    {
                        started = true
                        onUpdate("started")
                    }
                    "done" ->
                    {
                        onUpdate("done")
                        break
                    }
                    else ->
                    {
                        onUpdate(if (status == "full") "full" else "error")
                        break
                    }
                }
            }
        }
        catch (e: java.net.NoRouteToHostException)
        {
            println("No route to board: ${e.message}")
            onUpdate("timeout")
        }
        catch (e: java.net.ConnectException)
        {
            // connectSocket only lets a real refusal through, a live host with nothing listening on
            // that port. Every other connect errno has already been retried and reads as a timeout.
            val unreachable = e.message?.contains("EHOSTUNREACH") == true ||
                              e.message?.contains("ENETUNREACH") == true

            println("Connect failed: ${e.message}")
            onUpdate(if (unreachable) "timeout" else "refused")
        }
        catch (e: java.net.SocketTimeoutException)
        {
            when
            {
                // Once the relay has moved the command happened, a missing done only means we
                // stopped hearing about it
                started -> onUpdate("done")
                answered ->
                {
                    println("Queued command never reported back: ${e.message}")
                    onUpdate("lost")
                }
                socket != null ->
                {
                    // Connected but the board never answered. On a relayed path this is more often
                    // a slow link than a dead board, but either way the command is not confirmed.
                    println("Connected but no reply: ${e.message}")
                    onUpdate("noreply")
                }
                else ->
                {
                    println("Timed out: ${e.message}")
                    onUpdate("timeout")
                }
            }
        }
        catch (e: Exception)
        {
            println("Error during connect or transmission: ${e.message}")
            onUpdate(when
            {
                started -> "done"
                answered -> "lost"
                e is java.net.SocketException -> "reset"
                else -> "error"
            })
        }
        finally
        {
            socket?.close()
        }
    }.start()
}

// Asks the board to answer without touching a relay, the same probe the proxy uses. "status" is not
// a request the board knows, and the firmware answers an unknown request with error straight away
// from a branch that never queues. Any answer at all proves the board's loop is running; a bare
// connect proves nothing, since the network stack accepts even when the loop has hung.
fun probeBoard(IP_address : String, port : Int, onResult: (Boolean, Long) -> Unit)
{
    Thread {
        val started = SystemClock.elapsedRealtime()
        var socket : Socket? = null
        var answered = false

        try
        {
            socket = connectSocket(IP_address, port)
            socket.soTimeout = READ_TIMEOUT_MILLIS

            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            writer.write(createJsonPacket("status"))
            writer.newLine()
            writer.flush()

            val line = BufferedReader(InputStreamReader(socket.getInputStream())).readLine()
            answered = line != null && JSONObject(line).has("response")
        }
        catch (e: Exception)
        {
            println("Board probe failed: ${e.message}")
        }
        finally
        {
            socket?.close()
        }

        onResult(answered, SystemClock.elapsedRealtime() - started)
    }.start()
}

class MainActivity : AppCompatActivity()
{
    private var active_profile = 1
    private var profile_ids = mutableListOf<Int>()
    private var current_toast: Toast? = null
    private val toast_handler = Handler(Looper.getMainLooper())
    private var toast_shown_at = 0L
    private val button_states = mutableMapOf<Int, ButtonState>()
    private val probe_handler = Handler(Looper.getMainLooper())
    private var probing = false
    // Bumped whenever the address being probed changes, so a probe answering for the old one is dropped
    private var probe_generation = 0

    private fun buttonState(button : Button) = button_states[button.id] ?: ButtonState.IDLE

    private fun setButtonState(button : Button, state : ButtonState)
    {
        button_states[button.id] = state
        button.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, when (state)
        {
            ButtonState.QUEUED -> R.color.accent_queued
            ButtonState.RUNNING -> R.color.accent_running
            else -> R.color.accent
        }))
        // Black text and icons disappear into the darkest blue
        val foreground = ContextCompat.getColor(this,
            if (state == ButtonState.QUEUED) R.color.white else R.color.black)
        button.setTextColor(foreground)
        (button as? MaterialButton)?.iconTint = ColorStateList.valueOf(foreground)
        // Half tone comes from the view's own alpha, not a translucent tint. backgroundTint is a
        // SRC_IN colour filter, which takes the tint's RGB but keeps the drawable's alpha, so an
        // alpha baked into the colour is thrown away and the button stays fully opaque.
        button.alpha = if (state == ButtonState.PENDING) HALF_TONE_ALPHA else 1.0f
    }

    private fun showToast(message: String)
    {
        // A newer message supersedes anything still waiting its turn
        toast_handler.removeCallbacksAndMessages(null)
        current_toast?.cancel()
        current_toast = Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT)
        current_toast?.show()
        toast_shown_at = SystemClock.uptimeMillis()
    }

    // Cuts the toast on screen short instead of replacing it outright, so two results landing
    // close together do not steal each other off screen before either is readable
    private fun queueToast(message: String)
    {
        val since = SystemClock.uptimeMillis() - toast_shown_at

        // With nothing on screen there is nothing to cancel, so none of the waiting below applies.
        // Paying it anyway put every result half a second behind the board it was reporting on.
        if (since >= TOAST_VISIBLE_MILLIS)
        {
            showToast(message)
            return
        }

        toast_handler.postDelayed({
            current_toast?.cancel()
            toast_handler.postDelayed({ showToast(message) }, TOAST_GAP_MILLIS)
        }, max(0L, MIN_TOAST_MILLIS - since))
    }

    override fun onCreate(savedInstanceState: Bundle?)
    {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val btn_on = findViewById<Button>(R.id.btn_on)
        val btn_fs = findViewById<Button>(R.id.btn_fs)
        val btn_fr = findViewById<Button>(R.id.btn_fr)
        val btn_rb = findViewById<Button>(R.id.btn_rb)
        val toggle_lan_wan = findViewById<ToggleButton>(R.id.toggle_lan_wan)
        val profile_grid = findViewById<GridLayout>(R.id.profile_grid)

        loadProfileList()
        active_profile = prefs().getInt("Active_Profile", profile_ids.first())
        if (!profile_ids.contains(active_profile))
        {
            active_profile = profile_ids.first()
        }
        loadData()

        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.INTERNET), INTERNET_PERMISSION_CODE)

        btn_on.setOnClickListener {
            sendCommand(btn_on, "turn_pc_on", "Turning on")
        }

        btn_fs.setOnClickListener {
            sendCommand(btn_fs, "force_shutdown_pc", "Shutting down")
        }

        btn_fr.setOnClickListener {
            forceRestart(btn_fr)
        }

        // Like the proxy page, this one asks first: it is the one button that does something other
        // than what the rest are about, it restarts the switch board and leaves the PC alone
        btn_rb.setOnClickListener {
            if (buttonState(btn_rb) != ButtonState.IDLE)
            {
                return@setOnClickListener
            }

            AlertDialog.Builder(this)
                .setTitle("Restart board?")
                .setMessage("This restarts the switch board itself, not the PC. The PC is left alone. Used to apply a main.py pushed over WebREPL.")
                .setPositiveButton("Restart") { _, _ ->
                    sendCommand(btn_rb, "reboot_board", "Restarting board")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        toggle_lan_wan.setOnClickListener {
            // LAN if it's changing from LAN to WAN
            // WAN if it's changing from WAN to LAN
            val network_mode_change = if (toggle_lan_wan.isChecked) "LAN" else "WAN"
            saveData(network_mode_change)
            loadData()
            probeNow()
        }

        // A new address or port is a different board, so the old answer no longer applies
        findViewById<EditText>(R.id.textIP).setOnFocusChangeListener { _, has_focus ->
            if (!has_focus) probeNow()
        }
        findViewById<EditText>(R.id.textPort).setOnFocusChangeListener { _, has_focus ->
            if (!has_focus) probeNow()
        }

        // Column count depends on the width the grid is given, so wait for layout
        profile_grid.post {
            buildProfileTiles()
        }
    }

    override fun onResume()
    {
        super.onResume()

        probing = true
        probeNow()
    }

    override fun onPause()
    {
        super.onPause()

        probing = false
        probe_handler.removeCallbacksAndMessages(null)
        saveData()
    }

    private fun currentTarget() : Pair<String, Int>
    {
        val ip_address = findViewById<EditText>(R.id.textIP).text.toString().trim()
        val port_text = findViewById<EditText>(R.id.textPort).text.toString().trim()
        val port = if (port_text.isEmpty()) 7776 else port_text.toIntOrNull() ?: 7776
        return Pair(ip_address, port)
    }

    private fun showBoardStatus(text : String, color : Int)
    {
        val view = findViewById<TextView>(R.id.text_board_status)
        view.text = text
        view.setTextColor(ContextCompat.getColor(this, color))
    }

    // Starts a probe now and every PROBE_INTERVAL_MILLIS after, while the app is in front
    private fun probeNow()
    {
        probe_handler.removeCallbacksAndMessages(null)
        probe_generation++

        if (!probing)
        {
            return
        }

        val (ip_address, port) = currentTarget()
        if (ip_address.isEmpty())
        {
            showBoardStatus("Board: no address", R.color.status_unknown)
            return
        }

        val generation = probe_generation
        if (findViewById<TextView>(R.id.text_board_status).text.isEmpty())
        {
            showBoardStatus("Board: checking…", R.color.status_unknown)
        }

        probeBoard(ip_address, port) { answered, millis ->
            runOnUiThread {
                if (generation != probe_generation || !probing)
                {
                    return@runOnUiThread
                }

                if (answered)
                {
                    showBoardStatus("Board: answering · $millis ms", R.color.status_up)
                }
                else
                {
                    showBoardStatus("Board: not answering", R.color.status_down)
                }

                probe_handler.postDelayed({ probeNow() }, PROBE_INTERVAL_MILLIS)
            }
        }
    }

    private fun prefs() = getSharedPreferences("SharedPreferences", MODE_PRIVATE)

    private fun failureMessage(reason : String) = when (reason)
    {
        "refused" -> "Connection refused"
        "timeout" -> "Timed out"
        "noreply" -> "No answer from board"
        "lost" -> "Lost the board while queued"
        "full" -> "Busy, command dropped"
        else -> "Error sending command"
    }

    // The button itself stands in for the old "Sending command..." toast. It goes half tone while
    // the board has yet to answer, goes darkest while queued behind another command, darkens while
    // the relay is held, and ignores presses until the board says the relay let go. Only the start
    // of a command and failures are toasted.
    private fun sendCommand(button : Button, request : String, success_message : String)
    {
        if (buttonState(button) != ButtonState.IDLE)
        {
            return
        }

        val (ip_address, port) = currentTarget()

        setButtonState(button, ButtonState.PENDING)
        sendPackage(ip_address, port, request) { update ->
            runOnUiThread {
                when (update)
                {
                    "queued" -> setButtonState(button, ButtonState.QUEUED)
                    "started" ->
                    {
                        setButtonState(button, ButtonState.RUNNING)
                        queueToast(success_message)
                    }
                    "done" -> setButtonState(button, ButtonState.IDLE)
                    else ->
                    {
                        setButtonState(button, ButtonState.IDLE)
                        queueToast(failureMessage(update))
                    }
                }
            }
        }
    }

    // A force shutdown with a turn on queued straight behind it. The turn on is sent the moment the
    // force shutdown starts, so the board queues it and runs it once the relay has let go and the
    // board's gap after a force shutdown is over. The button stays dark until the turn on is done.
    private fun forceRestart(button : Button)
    {
        if (buttonState(button) != ButtonState.IDLE)
        {
            return
        }

        val (ip_address, port) = currentTarget()
        var turn_on_sent = false

        setButtonState(button, ButtonState.PENDING)
        sendPackage(ip_address, port, "force_shutdown_pc") { update ->
            runOnUiThread {
                when (update)
                {
                    "queued" -> if (!turn_on_sent) setButtonState(button, ButtonState.QUEUED)
                    "started" ->
                    {
                        if (turn_on_sent)
                        {
                            return@runOnUiThread
                        }
                        turn_on_sent = true
                        setButtonState(button, ButtonState.RUNNING)
                        queueToast("Restarting")

                        sendPackage(ip_address, port, "turn_pc_on") { on_update ->
                            runOnUiThread {
                                when (on_update)
                                {
                                    "queued", "started" -> setButtonState(button, ButtonState.RUNNING)
                                    "done" -> setButtonState(button, ButtonState.IDLE)
                                    else ->
                                    {
                                        setButtonState(button, ButtonState.IDLE)
                                        queueToast("Shut down, but turn on failed: " + failureMessage(on_update))
                                    }
                                }
                            }
                        }
                    }
                    // The force shutdown's own done is not the end, the turn on carries the button
                    "done" -> if (!turn_on_sent) setButtonState(button, ButtonState.IDLE)
                    else ->
                    {
                        if (!turn_on_sent)
                        {
                            setButtonState(button, ButtonState.IDLE)
                            queueToast(failureMessage(update))
                        }
                    }
                }
            }
        }
    }

    private fun loadProfileList()
    {
        val saved = prefs().getString("Profile_Ids", null)
        profile_ids = saved?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.toMutableList() ?: mutableListOf()

        // Carries over the three profiles from before profiles were a list
        if (profile_ids.isEmpty())
        {
            profile_ids = mutableListOf(1, 2, 3)
            saveProfileList()
        }
    }

    private fun saveProfileList()
    {
        prefs().edit().putString("Profile_Ids", profile_ids.joinToString(",")).apply()
    }

    private fun defaultProfileName(id : Int) = "Profile " + (profile_ids.indexOf(id) + 1)

    private fun profileName(id : Int) : String
    {
        val saved = prefs().getString("Profile_Name_$id", null)
        return if (saved.isNullOrBlank()) defaultProfileName(id) else saved
    }

    private fun buildProfileTiles()
    {
        val grid = findViewById<GridLayout>(R.id.profile_grid)
        val tile_size = resources.getDimensionPixelSize(R.dimen.profile_tile_size)
        val tile_margin = resources.getDimensionPixelSize(R.dimen.profile_tile_margin)

        val parent = grid.parent as View
        var available = parent.width - parent.paddingLeft - parent.paddingRight
        if (available <= 0)
        {
            available = resources.displayMetrics.widthPixels
        }

        grid.removeAllViews()
        grid.columnCount = max(1, available / (tile_size + tile_margin * 2))

        for ((index, id) in profile_ids.withIndex())
        {
            val tile = makeTile((index + 1).toString(), id == active_profile)
            tile.setOnClickListener {
                switchProfile(id)
            }
            tile.setOnLongClickListener {
                showProfileOptions(id)
                true
            }
            grid.addView(tile)
        }

        val add_tile = makeTile("+", false)
        add_tile.setOnClickListener {
            addProfile()
        }
        grid.addView(add_tile)

        updateProfileName()
    }

    private fun makeTile(label : String, active : Boolean) : Button
    {
        val tile_size = resources.getDimensionPixelSize(R.dimen.profile_tile_size)
        val tile_margin = resources.getDimensionPixelSize(R.dimen.profile_tile_margin)

        return Button(this).apply {
            // Center alignment, otherwise GridLayout lines tiles up by text baseline
            layoutParams = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, GridLayout.CENTER),
                GridLayout.spec(GridLayout.UNDEFINED, GridLayout.CENTER)
            ).apply {
                width = tile_size
                height = tile_size
                setMargins(tile_margin, tile_margin, tile_margin, tile_margin)
            }
            text = label
            setTextColor(Color.BLACK)
            // Shrinks two digit numbers to fit, enlarges the plus to match a digit optically
            val text_scale = when
            {
                label == "+" -> 1.35f
                label.length == 1 -> 1.0f
                else -> 0.75f
            }
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.profile_tile_text) * text_scale)
            minWidth = 0
            minHeight = 0
            setPadding(0, 0, 0, 0)
            backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(context, if (active) R.color.accent else R.color.profile_inactive))
        }
    }

    private fun updateProfileName()
    {
        findViewById<TextView>(R.id.text_profile_name).text = profileName(active_profile)
    }

    private fun switchProfile(id : Int)
    {
        saveData()
        active_profile = id
        prefs().edit().putInt("Active_Profile", id).apply()
        loadData()
        buildProfileTiles()
        probeNow()
    }

    private fun addProfile()
    {
        if (profile_ids.size >= MAX_PROFILES)
        {
            showToast("Do you really need more?")
            return
        }

        saveData()

        val new_id = (profile_ids.maxOrNull() ?: 0) + 1
        profile_ids.add(new_id)
        saveProfileList()

        active_profile = new_id
        prefs().edit().putInt("Active_Profile", new_id).apply()
        loadData()
        buildProfileTiles()
    }

    private fun showProfileOptions(id : Int)
    {
        AlertDialog.Builder(this)
            .setTitle(profileName(id))
            .setItems(arrayOf("Rename", "Delete")) { _, which ->
                if (which == 0)
                {
                    showRenameDialog(id)
                }
                else
                {
                    confirmDelete(id)
                }
            }
            .show()
    }

    private fun showRenameDialog(id : Int)
    {
        val input = EditText(this).apply {
            setText(profileName(id))
            setSelection(text.length)
        }

        AlertDialog.Builder(this)
            .setTitle("Rename profile")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs().edit().putString("Profile_Name_$id", input.text.toString().trim()).apply()
                updateProfileName()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(id : Int)
    {
        if (profile_ids.size <= 1)
        {
            showToast("Can't delete the only profile")
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Delete " + profileName(id) + "?")
            .setPositiveButton("Delete") { _, _ ->
                deleteProfile(id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteProfile(id : Int)
    {
        profile_ids.remove(id)
        saveProfileList()

        prefs().edit()
            .remove("Saved_LAN_IP_$id")
            .remove("Saved_WAN_IP_$id")
            .remove("Saved_Port_$id")
            .remove("Saved_Network_Mode_$id")
            .remove("Profile_Name_$id")
            .apply()

        if (active_profile == id)
        {
            active_profile = profile_ids.first()
            prefs().edit().putInt("Active_Profile", active_profile).apply()
            loadData()
        }

        buildProfileTiles()
    }

    private fun saveData(network_mode_change : String = "none")
    {
        val ip_input = findViewById<EditText>(R.id.textIP).text.toString()
        val port_input = findViewById<EditText>(R.id.textPort).text.toString()
        // false = LAN, true = WAN
        val network_mode = findViewById<ToggleButton>(R.id.toggle_lan_wan).isChecked

        val editor = prefs().edit()

        editor.putInt("Active_Profile", active_profile)
        editor.putString("Saved_Port_$active_profile", port_input)
        editor.putBoolean("Saved_Network_Mode_$active_profile", network_mode)
        if (network_mode_change == "LAN")
        {
            editor.putString("Saved_LAN_IP_$active_profile", ip_input)
        }
        else if (network_mode_change == "WAN" || network_mode)
        {
            editor.putString("Saved_WAN_IP_$active_profile", ip_input)
        }
        else
        {
            editor.putString("Saved_LAN_IP_$active_profile", ip_input)
        }
        editor.apply()
    }

    private fun loadData()
    {
        val ip_input = findViewById<EditText>(R.id.textIP)
        val port_input = findViewById<EditText>(R.id.textPort)
        val toggle_lan_wan = findViewById<ToggleButton>(R.id.toggle_lan_wan)

        // false = LAN, true = WAN
        val network_mode = prefs().getBoolean("Saved_Network_Mode_$active_profile", false)

        if (network_mode)
        {
            ip_input.setText(prefs().getString("Saved_WAN_IP_$active_profile", ""))
        }
        else
        {
            ip_input.setText(prefs().getString("Saved_LAN_IP_$active_profile", ""))
        }
        port_input.setText(prefs().getString("Saved_Port_$active_profile", ""))
        toggle_lan_wan.isChecked = network_mode
    }
}
