package org.sqlchain.messenger

import android.Manifest
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.sqlchain.core.Api
import org.sqlchain.core.Bip39
import org.sqlchain.core.Inbox
import org.sqlchain.core.Key
import org.sqlchain.core.Secp256k1
import org.sqlchain.core.Vault
import org.sqlchain.core.Wallet
import org.sqlchain.core.toHex
import org.json.JSONObject
import org.sqlchain.messenger.ui.CUSTOM_NETWORK_TAG
import java.security.SecureRandom
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What a user does, end to end: the app on a device or emulator, against a live network whose
 * node runs a faucet and has a miner. android/e2e.sh runs these (docs/ANDROID.md §2): it passes
 * the node's URL as the instrumentation argument `node`, without which they are skipped.
 *
 * They run against the e2e build of the app (org.sqlchain.messenger.e2e), never an installed
 * messenger: each test starts by clearing the app's key and data, as a fresh install. Each makes
 * its own keys; the other side of a conversation, or another phone, is played by the core
 * library, in the test. A
 * run asks the faucet for three accounts (a faucet serves 20 requests an hour to one address).
 */
@RunWith(AndroidJUnit4::class)
class EndToEndTest {
    @get:Rule
    val ui = createEmptyComposeRule()

    private val node: String = InstrumentationRegistry.getArguments().getString("node").orEmpty().trimEnd('/')
    private lateinit var app: ActivityScenario<MainActivity>

    @Before
    fun freshInstall() {
        assumeTrue("pass -Pandroid.testInstrumentationRunnerArguments.node=URL", node.isNotEmpty())
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        check(ctx.packageName == "org.sqlchain.messenger.e2e") { "these tests delete the app's key: e2e build only" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // Notifications allowed, as the user would: else Android's request covers the app (13 on).
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        // The app's state lives as long as its process, across tests: forgotten, key and data.
        instrumentation.runOnMainSync { ctx.messenger.forgetKey() }
        app = ActivityScenario.launch(MainActivity::class.java)
    }

    @After
    fun close() {
        if (::app.isInitialized) app.close()
    }

    /** Welcome → "Create account using faucet" → inbox → new chat → a message each way. */
    @Test
    fun aNewUserGetsCreditsAndChats() {
        val bob = funded()                              // the other side of the conversation
        Inbox(bob).install()
        val bobAcc = assertNotNull(bob.account()).getLong("id")

        connect()
        click("Create account using faucet")
        click("I have written them down")              // the recovery words are shown first
        click("Continue and get credits")
        // Home opens on Chats; the account exists once a block includes the faucet's credits.
        waitFor("Activate your account", "Create your inbox")
        ui.onNode(isSelectable() and hasText("Chats")).assertIsSelected()
        click("Create my inbox", seconds = 120)
        waitFor("No messages yet")
        // A notice says so. Swiped away: over the settings below, it takes their taps while it shows.
        dismissNotice("Your inbox is ready")
        // The top line says whether the node answers, not the block it last reported.
        assertTrue(ui.onAllNodes(hasText(" · online", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodes(hasText(" · block ", substring = true)).fetchSemanticsNodes().isEmpty())
        // The node tells the app what changes (GET /events). With checks 5 minutes apart, Bob's
        // reply below still shows within seconds.
        ui.onNode(isSelectable() and hasText("Account")).performClick()
        waitUntil("the node tells the app what changes", 60) {
            ui.onAllNodes(hasText("As they come, told by your node", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        click("Check for new messages")
        click("Every 5 minutes")
        ui.onNode(isSelectable() and hasText("Chats")).performClick()
        waitFor("No messages yet")

        ui.onNode(hasContentDescription("New chat") and hasClickAction()).performClick()
        ui.onNode(hasSetTextAction() and hasText("Name")).performTextInput("Bob")
        ui.onNode(hasSetTextAction() and hasText("Account number or public key")).performTextInput("#$bobAcc")
        click("Chat")
        waitFor("account #$bobAcc · end-to-end encrypted")      // "Chat" opens the conversation

        val hello = "Hello Bob, from the app at ${System.currentTimeMillis()}"
        ui.onNode(hasSetTextAction()).performTextInput(hello)
        ui.onNode(hasContentDescription("Send") and isEnabled()).performClick()
        waitUntil("the message is in a block", 120) {
            ui.onAllNodes(hasContentDescription("In a block"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        val got = poll("Bob receives the message") { Inbox(bob).fetch(0).firstOrNull { it.message?.text == hello } }
        assertTrue(got.ok, got.problem)
        val reply = "Hi, this is Bob at ${System.currentTimeMillis()}"
        val sent = Inbox(bob).send(got.senderAcc, assertNotNull(got.senderPub), reply)
        // Told by the node, from the pool or from its block: not at the next check, 5 minutes on.
        waitFor(reply, seconds = 30)
        assertEquals("ok", bob.waitFor(sent.getString("tx_hash")).getString("status"))
        waitUntil("the reply is shown in a block", 120) {
            ui.onAllNodes(hasContentDescription("Not in a block yet"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }

        ui.onNode(hasContentDescription("Back") and hasClickAction()).performClick()
        waitFor("Bob")                                  // the chat list
        waitFor(reply)
        ui.onNode(isSelectable() and hasText("Account")).performClick()
        waitFor("Account #${got.senderAcc}")

        // The new contact is also on the chain, encrypted, for the recovery words to bring back.
        val (words, index) = assertNotNull(SecretStore(ApplicationProvider.getApplicationContext()).load())
        val me = Wallet(Api(node), Key.fromMnemonic(words, index))
        val bobThere = poll("the app stores Bob on the chain") { Vault(me).load().first["contact:$bobAcc"] }
        assertEquals("Bob", bobThere.getString("name"))
        // The reply was shown without deleting it from the chain: that waits a day by default.
        assertEquals(listOf(reply), Inbox(me).fetch(0).map { it.message?.text })

        // The reply came while the app showed it: no notification.
        assertTrue(chatNotifications(bobAcc).isEmpty())
        // Closed, the app stays in touch with its node (a service, with its own notification), and
        // notifies Bob's next message as it comes: else it would check 5 minutes on.
        app.moveToState(Lifecycle.State.CREATED)
        poll("the background service runs", seconds = 30) { notifications().firstOrNull { it.notification.channelId == Notifier.CONNECTION } }
        val more = "Are you there? Bob at ${System.currentTimeMillis()}"
        Inbox(bob).send(got.senderAcc, assertNotNull(got.senderPub), more)
        val shown = poll("a notification of Bob's message", seconds = 30) {
            chatNotifications(bobAcc).firstOrNull { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == more }
        }
        assertEquals(Notifier.MESSAGES, shown.notification.channelId)
        val style = assertNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown.notification))
        assertEquals(listOf(more), style.messages.map { it.text.toString() })        // only what is unread
        assertEquals("Bob", style.messages.single().person?.name?.toString())
        // Tapped, it opens the conversation, and goes away.
        tap(assertNotNull(shown.notification.contentIntent))
        waitFor("account #$bobAcc · end-to-end encrypted")
        waitFor(more)
        waitUntil("the notification goes away", 30) { chatNotifications(bobAcc).isEmpty() }

        // Turned off in the app, the service stops.
        ui.onNode(hasContentDescription("Back") and hasClickAction()).performClick()
        ui.onNode(isSelectable() and hasText("Account")).performClick()
        ui.onNode(isToggleable() and hasText("Notifications")).scrolledTo().performClick()
        waitFor("Off: new messages show when you open the app")
        waitUntil("the background service stops", 30) { notifications().none { it.notification.channelId == Notifier.CONNECTION } }
    }

    /** "I have recovery words" brings an account back; credits go to any address the chain takes. */
    @Test
    fun recoveryWordsRestoreAnAccount() {
        val words = Bip39.generate()
        val me = funded(Key.fromMnemonic(words, 0))
        Inbox(me).install()
        val acc = assertNotNull(me.account()).getLong("id")
        // A message the old phone downloaded, but did not delete yet: it comes back too.
        val kept = "kept on the chain at ${System.currentTimeMillis()}"
        assertEquals("ok", me.waitFor(Inbox(me).send(acc, me.key.pub, kept).getString("tx_hash")).getString("status"))
        // What another phone stored for this key: its name and notes, and a contact.
        Vault(me).write(mapOf(
            "profile" to JSONObject().put("name", "Ana").put("notes", "notes from my old phone").put("updated", 1),
            "contact:$acc" to JSONObject().put("acc", acc).put("pub", me.key.pub.toHex()).put("name", "Ana, elsewhere")
                .put("notes", "a contact from my old phone").put("updated", 1),
        ))

        connect()
        click("I have recovery words")
        ui.onNode(hasSetTextAction() and hasText("Recovery words")).performTextInput(words)
        click("Restore")
        ui.onNode(isSelectable() and hasText("Account")).performClick()
        waitFor("Ana")                                  // the profile, from the chain
        waitFor("notes from my old phone")
        waitFor("Anyone can write to me")               // the inbox these words made
        ui.onNode(isSelectable() and hasText("Contacts")).performClick()
        waitFor("Ana, elsewhere")
        waitFor("a contact from my old phone")
        ui.onNode(isSelectable() and hasText("Chats")).performClick()
        waitFor(kept)
        ui.onNode(isSelectable() and hasText("Account")).performClick()

        // A key that is not a point of the curve is still an address: only faucets refuse it.
        val offCurve = generateSequence { byteArrayOf(2) + ByteArray(32).also { SecureRandom().nextBytes(it) } }
            .first { !Secp256k1.isPublicKey(it) }.toHex()
        sendCredits(offCurve, 1000)
        waitFor("Sent 1 kcr.")
        val credits = assertNotNull(me.api.account(offCurve), "no account for $offCurve").getLong("credits")
        assertTrue(credits in 900L..1000L, "$credits credits")
        // A malformed key is not.
        sendCredits("04" + offCurve.drop(2), 1000)
        waitFor("A public key starts with 02 or 03.")

        // A notice shows once: another screen of the app (here recreated, as opened from a
        // notification) does not show it again. The app's state outlives its screens.
        app.recreate()
        ui.waitForIdle()
        assertTrue(ui.onAllNodes(hasText("A public key starts with 02 or 03.")).fetchSemanticsNodes().isEmpty(), "shown again")
        // One given while the app was away shows when it comes back.
        app.moveToState(Lifecycle.State.CREATED)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { ctx.messenger.notice = "Given while away" }
        app.moveToState(Lifecycle.State.RESUMED)
        waitFor("Given while away")
    }

    /** Another address entered while the app still searches the last one: the app uses the new one. */
    @Test
    fun aNewAddressReplacesASearchInProgress() {
        enterAddress("192.0.2.1")                       // TEST-NET-1: never answers, the search waits
        enterAddress(node.removePrefix("http://"))
        waitUntil("a node of the network answers", 60) { nodesFound() }
    }

    // helpers ------------------------------------------------------------------------------------

    /** The welcome screen's custom network: the node under test. */
    private fun connect() {
        enterAddress(node.removePrefix("http://"))
        waitUntil("a node of the network answers", 60) { nodesFound() }
    }

    private fun enterAddress(address: String) {
        ui.onNode(hasTestTag(CUSTOM_NETWORK_TAG)).performClick()
        ui.onNode(hasSetTextAction() and hasText("Node address")).performTextReplacement(address)
        click("Connect")
    }

    /** The welcome screen says "1 node" or "3 nodes". */
    private fun nodesFound(): Boolean =
        ui.onAllNodes(textMatches(Regex("\\d+ nodes?"))).fetchSemanticsNodes().isNotEmpty()

    private fun sendCredits(to: String, amount: Long) {
        ui.onNode(hasSetTextAction() and hasText("Public key or account number")).scrolledTo().performTextReplacement(to)
        ui.onNode(hasSetTextAction() and hasText("Credits")).scrolledTo().performTextReplacement("$amount")
        click("Send")
    }

    /** A new key with an account: the faucet's credits, once a block includes them. */
    private fun funded(key: Key = Key.random()): Wallet {
        val w = Wallet(Api(node), key)
        val r = w.api.faucet(key.pub.toHex())
        assertEquals("ok", w.waitFor(r.getString("tx_hash")).getString("status"))
        return w
    }

    /** Wait until the button (or other clickable) with this text is on screen and enabled; click it. */
    /** The app's notifications, as Android shows them. */
    private fun notifications(): List<StatusBarNotification> =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(NotificationManager::class.java).activeNotifications.toList()

    private fun chatNotifications(peer: Long) = notifications().filter { it.tag == "chat-$peer" }

    /** As a tap on a notification. The app is not on screen: Android 14 on starts its screen only
     *  if the sender allows it. */
    private fun tap(intent: PendingIntent) {
        val options = if (Build.VERSION.SDK_INT >= 34) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()
        } else null
        intent.send(ApplicationProvider.getApplicationContext(), 0, null, null, null, null, options)
    }

    private fun click(text: String, seconds: Int = 30) {
        val m = hasText(text) and hasClickAction() and isEnabled()
        waitUntil("an enabled \"$text\"", seconds) { ui.onAllNodes(m).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(m).scrolledTo().performClick()
    }

    /** Wait until one of these texts is on screen. */
    private fun waitFor(vararg texts: String, seconds: Int = 90) =
        waitUntil(texts.joinToString(" or ") { "\"$it\"" } + " on screen", seconds) {
            texts.any { ui.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty() }
        }

    private fun waitUntil(what: String, seconds: Int, cond: () -> Boolean) {
        try {
            ui.waitUntil(seconds * 1000L) { cond() }
        } catch (e: ComposeTimeoutException) {
            // What was on screen instead: the texts of each window (the activity, a dialog).
            val screen = runCatching {
                ui.onAllNodes(isRoot()).fetchSemanticsNodes().joinToString("\n--- window\n") { texts(it).joinToString("\n") } +
                    ui.onAllNodes(isNotice, useUnmergedTree = true).fetchSemanticsNodes().joinToString("") {
                        "\n--- notice\n" + texts(it).joinToString("\n")
                    }
            }.getOrElse { "($it)" }
            throw AssertionError("timed out after $seconds s waiting for $what; on screen:\n$screen", e)
        }
    }

    /** A snackbar: it announces itself and can be swiped away. */
    private val isNotice = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and
        SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)

    /** Wait for the notice that says [text]; swipe it away, as one does to reach what it covers. */
    private fun dismissNotice(text: String) {
        val notice = isNotice and hasAnyDescendant(hasText(text, substring = true))
        waitUntil("the notice \"$text\"", 60) { ui.onAllNodes(notice, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(notice, useUnmergedTree = true).performSemanticsAction(SemanticsActions.Dismiss)
        waitUntil("the notice \"$text\" gone", 10) { ui.onAllNodes(notice, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    private fun texts(n: SemanticsNode): List<String> {
        val c = n.config
        val own = (c.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            c.getOrNull(SemanticsProperties.ContentDescription).orEmpty()).joinToString(" | ")
        val mark = (if (c.contains(SemanticsActions.OnClick)) " [click]" else "") +
            (c.getOrNull(SemanticsProperties.ToggleableState)?.let { " [$it]" } ?: "")
        return listOfNotNull(own.takeIf { it.isNotEmpty() }?.plus(mark)) + n.children.flatMap(::texts)
    }

    /** Ask until [f] returns something (off the UI: the chain). */
    private fun <T : Any> poll(what: String, seconds: Int = 90, f: () -> T?): T {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (true) {
            f()?.let { return it }
            check(System.currentTimeMillis() < end) { "timed out after $seconds s: $what" }
            Thread.sleep(2000)
        }
    }

    /** In a scrolling column, bring the node into view first (not every screen scrolls). */
    private fun SemanticsNodeInteraction.scrolledTo(): SemanticsNodeInteraction = also { runCatching { it.performScrollTo() } }

    private fun textMatches(re: Regex) = SemanticsMatcher("text matches $re") { n ->
        n.config.getOrNull(SemanticsProperties.Text)?.any { re.matches(it.text) } == true
    }
}
