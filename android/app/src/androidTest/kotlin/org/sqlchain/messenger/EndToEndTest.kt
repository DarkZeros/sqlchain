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
import androidx.compose.ui.test.hasAnyAncestor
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
import org.json.JSONObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.sqlchain.core.Api
import org.sqlchain.core.Bip39
import org.sqlchain.core.Document
import org.sqlchain.core.Inbox
import org.sqlchain.core.Key
import org.sqlchain.core.Kit
import org.sqlchain.core.MessageV1
import org.sqlchain.core.RoomCrypto
import org.sqlchain.core.RoomEntry
import org.sqlchain.core.RoomState
import org.sqlchain.core.Rooms
import org.sqlchain.core.Secp256k1
import org.sqlchain.core.Shared
import org.sqlchain.core.Sharing
import org.sqlchain.core.TxFailed
import org.sqlchain.core.Vault
import org.sqlchain.core.Wallet
import org.sqlchain.core.readOnly
import org.sqlchain.core.rows
import org.sqlchain.core.toHex
import org.sqlchain.messenger.ui.CUSTOM_NETWORK_TAG
import org.sqlchain.messenger.ui.NEW_DOC_TAG
import org.sqlchain.messenger.ui.NEW_ITEM_TAG
import org.sqlchain.messenger.ui.kitTag
import org.sqlchain.messenger.ui.requestTag
import java.security.SecureRandom
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What a user does, end to end: the app on a device or emulator, against a live network whose
 * node runs a faucet and has a miner. android/e2e.sh runs these (docs/ANDROID.md §2): it passes
 * the node's URL as the instrumentation argument `node`, without which they are skipped.
 *
 * They run against the e2e build of the app (org.sqlchain.messenger.e2e), never an installed
 * messenger: each test starts by clearing the app's key and data, as a fresh install. Each makes
 * its own keys; the other accounts (Bob, Eve, Carol) are played by the core library, with the
 * same SQL a raw client sends, and what the app shows is checked against what they read from the
 * chain. A run asks the faucet for a few accounts (a faucet serves 20 requests an hour to one
 * address, and each account is a new address).
 */
/** A picture of one pixel (PNG). */
private val DOT_PNG = java.util.Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=")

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

    /**
     * Welcome → "Create account using faucet" → only the tables asked for → a direct chat with Bob,
     * a message each way, told by the node as they come → a notification while closed → the chat
     * deleted: the room is gone for Bob, and each side's app deletes its own posts of it.
     */
    @Test
    fun aNewUserCreatesItsTablesAndChats() {
        val bob = funded()                              // the other side of the conversation
        bob.install(Kit.INBOX, Kit.POSTS)
        val bobAcc = accOf(bob)

        connect()
        click("Create account using faucet")
        click("I have written them down")              // the recovery words are shown first
        click("Continue and get credits")
        // Home opens on Chats; the tables can be made once a block includes the faucet's credits.
        waitFor("Activate your account", "Set up chats")
        ui.onNode(isSelectable() and hasText("Chats")).assertIsSelected()
        val (words, index) = assertNotNull(SecretStore(ApplicationProvider.getApplicationContext()).load())
        val me = Wallet(Api(node), Key.fromMnemonic(words, index))

        // Each table is one button, and only the tables pressed are made (here, not the Data tab's).
        createKit(Kit.INBOX, seconds = 120)
        dismissNotice("Your inbox is ready")
        val myAcc = accOf(me)
        createKit(Kit.POSTS)
        dismissNotice("Your posts table is ready")
        createKit(Kit.ROOMS)
        dismissNotice("Your rooms table is ready")
        waitFor("No chats yet")
        eventually("the tables on the chain", setOf(Kit.INBOX, Kit.POSTS, Kit.ROOMS)) { Kit.installed(me, myAcc) }
        // The top line says whether the node answers, not the block it last reported.
        assertTrue(ui.onAllNodes(hasText(" · online", substring = true)).fetchSemanticsNodes().isNotEmpty())
        // The node tells the app what changes (GET /events). With checks 5 minutes apart, Bob's
        // reply below still shows within seconds.
        tab("Account")
        waitUntil("the node tells the app what changes", 60) {
            ui.onAllNodes(hasText("As they come, told by your node", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        click("Check for new messages")
        click("Every 5 minutes")
        tab("Chats")
        waitFor("No chats yet")

        ui.onNode(hasContentDescription("New chat") and hasClickAction()).performClick()
        ui.onNode(hasSetTextAction() and hasText("Their name (for you)")).performTextInput("Bob")
        ui.onNode(hasSetTextAction() and hasText("Account number or public key")).performTextInput("#$bobAcc")
        click("Chat")
        waitFor("end-to-end encrypted")                // "Chat" opens the room
        // The room is in the app's rooms table, Bob in it; Bob's inbox has the invitation.
        val invitation = poll("Bob's inbox has the invitation") {
            Inbox(bob).fetch(0).firstOrNull { it.message?.kind == MessageV1.KIND_INVITE }
        }
        assertTrue(invitation.ok, invitation.problem)
        assertEquals(myAcc, invitation.senderAcc)
        val (owner, room, _) = MessageV1.parseInvite(invitation.message!!.content)
        assertEquals(myAcc, owner)
        val state = poll("Bob is in the room") { runCatching { Rooms(bob).state(myAcc, room) }.getOrNull() }
        assertEquals("direct", state.kind)
        assertEquals(setOf(myAcc to "owner", bobAcc to "member"), state.members.map { it.acc to it.role }.toSet())

        val hello = "Hello Bob, from the app at ${System.currentTimeMillis()}"
        ui.onNode(hasSetTextAction()).performTextInput(hello)
        ui.onNode(hasContentDescription("Send") and isEnabled()).performClick()
        waitUntil("the message is in a block", 120) {
            ui.onAllNodes(hasContentDescription("In a block"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        // Bob reads it as any client would: the room's log points to the post in the app's table.
        assertEquals(myAcc, poll("Bob reads the message") { textIn(bob, state, hello) }.author)
        assertEquals(1L, countPosts(me, myAcc, myAcc, room), "the app's message is in the app's posts table")

        val reply = "Hi, this is Bob at ${System.currentTimeMillis()}"
        val sent = post(bob, myAcc, room, reply)
        // Told by the node, from the pool or from its block: not at the next check, 5 minutes on.
        waitFor(reply, seconds = 30)
        assertEquals("ok", bob.waitFor(sent.getString("tx_hash")).getString("status"))

        ui.onNode(hasContentDescription("Back") and hasClickAction()).performClick()
        waitFor("Bob")                                  // the chat list
        waitFor(reply)

        // The reply came while the app showed it: no notification.
        assertTrue(roomNotifications(myAcc, room).isEmpty())
        // Closed, the app stays in touch with its node (a service, with its own notification), and
        // notifies Bob's next message as it comes: else it would check 5 minutes on.
        app.moveToState(Lifecycle.State.CREATED)
        poll("the background service runs", seconds = 30) { notifications().firstOrNull { it.notification.channelId == Notifier.CONNECTION } }
        val more = "Are you there? Bob at ${System.currentTimeMillis()}"
        post(bob, myAcc, room, more)
        val shown = poll("a notification of Bob's message", seconds = 30) {
            roomNotifications(myAcc, room).firstOrNull { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == more }
        }
        assertEquals(Notifier.MESSAGES, shown.notification.channelId)
        val style = assertNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown.notification))
        assertEquals(listOf(more), style.messages.map { it.text.toString() })        // only what is unread
        assertEquals("Bob", style.messages.single().person?.name?.toString())
        // Tapped, it opens the room, and goes away.
        tap(assertNotNull(shown.notification.contentIntent))
        waitFor("end-to-end encrypted")
        waitFor(more)
        waitUntil("the notification goes away", 30) { roomNotifications(myAcc, room).isEmpty() }

        // Deleted by its owner: the room is gone for Bob too, and the app deletes its own posts of
        // it. Bob's posts are in Bob's table: the room has no right to them, Bob's client deletes
        // them (Rooms.cleanUp, as Bob's app does when it sees the room gone).
        ui.onNode(hasContentDescription("More") and hasClickAction()).performClick()
        click("Delete chat")
        click("Delete")
        // Swiped away: it would cover the Notifications row, scrolled to the bottom, below.
        dismissNotice("Deleted. Each member's app deletes their own messages of it.")
        poll("the room is gone for Bob") { Rooms(bob).roomsOf(listOf(myAcc))[myAcc]?.takeIf { it.isEmpty() } }
        assertFailsWith<TxFailed> { Rooms(bob).state(myAcc, room) }
        poll("the app deletes its own posts of the room") { countPosts(me, myAcc, myAcc, room).takeIf { it == 0L } }
        assertEquals(2L, countPosts(bob, bobAcc, myAcc, room), "Bob's posts stay until Bob's client deletes them")
        assertEquals(listOf(myAcc to room), Rooms(bob).cleanUp(wait = true))
        assertEquals(0L, countPosts(bob, bobAcc, myAcc, room))

        // Turned off in the app, the service stops.
        tab("Account")
        ui.onNode(isToggleable() and hasText("Notifications")).scrolledTo().performClick()
        waitFor("Off: new messages show when you open the app")
        waitUntil("the background service stops", 30) { notifications().none { it.notification.channelId == Notifier.CONNECTION } }
    }

    /**
     * Requests come to the inbox, even while the app is closed (a notification); a sender can be
     * blocked, and the inbox then refuses them on the chain. An invitation is only a pointer: the
     * app joins what the room's owner says, without a rooms table of its own; removed, it shows the
     * room gone and deletes its own posts of it.
     */
    @Test
    fun requestsInvitationsAndGroups() {
        val words = Bip39.generate()
        val me = funded(Key.fromMnemonic(words, 0))
        me.install(Kit.INBOX, Kit.POSTS)               // no rooms table: joining others' needs none
        val myAcc = accOf(me)
        val bob = funded()
        bob.install(Kit.INBOX, Kit.POSTS, Kit.ROOMS)
        val bobAcc = accOf(bob)
        val eve = funded()
        val eveAcc = accOf(eve)

        restore(words)
        waitFor("Set up chats")                         // only the rooms table is missing
        waitUntil("the rooms table's button", 60) { ui.onAllNodes(hasTestTag(kitTag(Kit.ROOMS))).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(ui.onAllNodes(hasTestTag(kitTag(Kit.INBOX))).fetchSemanticsNodes().isEmpty(), "the inbox exists")
        assertTrue(ui.onAllNodes(hasTestTag(kitTag(Kit.POSTS))).fetchSemanticsNodes().isEmpty(), "the posts table exists")

        // Closed: Bob's request is notified as it comes; tapped, it opens the requests.
        app.moveToState(Lifecycle.State.CREATED)
        poll("the background service runs", seconds = 30) { notifications().firstOrNull { it.notification.channelId == Notifier.CONNECTION } }
        val hi = "Hi, it's Bob at ${System.currentTimeMillis()}"
        Inbox(bob).send(myAcc, me.key.pub, hi)
        val shown = poll("a notification of Bob's request", seconds = 60) { notifications().firstOrNull { it.tag == "requests" } }
        tap(assertNotNull(shown.notification.contentIntent))
        waitFor("Wants to be your contact: “$hi”")

        // Eve too; blocked, the inbox refuses her next one: the chain says so, not only the app.
        val spam = "buy cheap credits ${System.currentTimeMillis()}"
        Inbox(eve).send(myAcc, me.key.pub, spam)
        waitFor("Wants to be your contact: “$spam”", seconds = 60)
        ui.onNode(hasText("Block") and hasClickAction() and hasAnyAncestor(hasTestTag(requestTag(eveAcc)))).performClick()
        waitFor("Account #$eveAcc can no longer write to your inbox.")
        eventually("the inbox blocks Eve", false) {
            me.query("SELECT allowed FROM schema_$myAcc.contacts WHERE acc_id = $eveAcc").rows().single().getBoolean(0)
        }
        assertEquals("error", Inbox(eve).send(myAcc, me.key.pub, "again", wait = true).getString("status"))
        assertTrue(ui.onAllNodes(hasText(spam, substring = true)).fetchSemanticsNodes().isEmpty(), "Eve's request is gone")

        // Bob becomes a contact; then he invites the app to a group in his rooms table.
        ui.onNode(hasText("Add contact") and hasClickAction() and hasAnyAncestor(hasTestTag(requestTag(bobAcc)))).performClick()
        waitFor("Account #$bobAcc is now a contact.")
        val (room, made) = Rooms(bob).create("group", mapOf(myAcc to me.key.pub), "Trip to the lake", wait = true)
        assertEquals("ok", made.getString("status"))
        Inbox(bob).invite(myAcc, me.key.pub, bobAcc, room, "join us")
        waitFor("Invites you to a chat: “join us”", seconds = 60)
        click("Join")
        // The notice shows above the composer: over it, it took the tap on Send (an e2e run).
        noticeLeavesClear("You joined", hasContentDescription("Send"))
        waitFor("Trip to the lake")                     // the room's name, encrypted for its members
        waitFor("2 members · end-to-end encrypted")

        post(bob, bobAcc, room, "Welcome!")
        waitFor("Welcome!", seconds = 60)
        val thanks = "Thanks, Bob (${System.currentTimeMillis()})"
        ui.onNode(hasSetTextAction()).performTextInput(thanks)
        ui.onNode(hasContentDescription("Send") and isEnabled()).performClick()
        val state = Rooms(bob).state(bobAcc, room)
        assertEquals(myAcc, poll("Bob reads the app's message") { textIn(bob, state, thanks) }.author)
        poll("the app's post is in its own table") { countPosts(me, myAcc, bobAcc, room).takeIf { it == 1L } }

        // Removed by Bob: the app shows the room gone, and deletes its post of it from its table.
        val now = Rooms(bob).state(bobAcc, room)
        assertEquals("ok", Rooms(bob).remove(now, now.keys(bob.key, bobAcc), myAcc, wait = true).getString("status"))
        waitFor("This chat was deleted, or you are no longer in it.", seconds = 120)
        poll("the app deletes its own post", seconds = 120) { countPosts(me, myAcc, bobAcc, room).takeIf { it == 0L } }
        assertFailsWith<TxFailed>("the room says the app is not in it") { Rooms(me).state(bobAcc, room) }
    }

    /**
     * The Data tab: the profile's public and contacts levels, notes shared with chosen contacts,
     * what contacts share, and a shared document. Who may read what is checked on the chain, with
     * Carol, who is no contact.
     */
    @Test
    fun profileNotesAndDocumentsForChosenContacts() {
        val words = Bip39.generate()
        val me = funded(Key.fromMnemonic(words, 0))
        val myAcc = accOf(me)
        val bob = funded()
        bob.install(Kit.POSTS, Kit.DATA)
        val bobAcc = accOf(bob)
        val carol = funded()
        // Bob is a contact (stored on the chain by another phone), and shares a note (a document of
        // text) and a picture with the app.
        Vault(me).write(mapOf(
            "contact:$bobAcc" to JSONObject().put("acc", bobAcc).put("pub", bob.key.pub.toHex()).put("name", "Bob")
                .put("notes", "").put("updated", 1),
        ))
        val recipe = Shared(bob).putItem(bobAcc, Sharing.newItemId(), 1,
            JSONObject().put("kind", Sharing.KIND_DOC).put("title", "Bob's recipe").put("type", Document.TEXT),
            listOf(me.key.pub), wait = true, data = "two eggs, one onion".toByteArray())
        val picture = Shared(bob).putItem(bobAcc, Sharing.newItemId(), 1,
            JSONObject().put("kind", Sharing.KIND_DOC).put("title", "Bob's dot").put("type", "image/png").put("name", "dot.png"),
            listOf(me.key.pub), wait = true, data = DOT_PNG)
        assertEquals(listOf("ok", "ok"), listOf(recipe.getString("status"), picture.getString("status")))

        restore(words)
        tab("Data")
        waitFor("Bob's recipe", seconds = 90)           // shared with me: read from Bob's table
        click("Bob's recipe")
        waitFor("two eggs, one onion")
        click("Close")
        waitFor("Bob's dot")
        click("Bob's dot")
        waitFor("dot.png")
        waitFor("image/png", substring = true)
        ui.onNode(hasContentDescription("dot.png")).assertExists()      // the picture is shown
        click("Close")

        waitFor("Profile and data")
        createKit(Kit.PROFILE)
        dismissNotice("Your profile table is ready")
        createKit(Kit.DATA)
        dismissNotice("Your data table is ready")
        eventually("the tables on the chain", setOf(Kit.PROFILE, Kit.DATA)) { Kit.installed(me, myAcc) }

        // The profile: a public name, and an "about" for Bob only.
        val about = "phone +34 600 ${System.currentTimeMillis() % 1000}"
        ui.onNode(hasText("Public") and hasClickAction()).performClick()
        ui.onAllNodes(hasSetTextAction() and hasText("Name"))[0].performTextInput("Ana")
        ui.onAllNodes(hasSetTextAction() and hasText("About"))[1].performTextInput(about)
        ui.onNode(hasText("Bob") and hasClickAction()).performClick()
        click("Save")
        waitFor("Profile saved: public for everyone, the rest for 1 contact.")
        eventually("Bob reads both levels", """{"about":"$about","name":"Ana"}""") { canonical(Shared(bob).profileOf(myAcc, me.key.pub)) }
        assertEquals("""{"name":"Ana"}""", canonical(Shared(carol).profileOf(myAcc, me.key.pub)), "Carol reads only the public level")

        // A note for Bob only; then a new version for nobody: Bob can no longer read it.
        ui.onNode(hasTestTag(NEW_ITEM_TAG)).scrolledTo().performClick()
        ui.onNode(hasSetTextAction() and hasText("Title")).performTextInput("Keys")
        ui.onNode(hasSetTextAction() and hasText("Text")).performTextInput("under the mat")
        ui.onNode(hasText("Bob") and hasClickAction()).performClick()
        click("Save")
        waitFor("Saved, shared with 1.")
        eventually("Bob reads the note", listOf("under the mat")) { Shared(bob).itemsOf(myAcc, me.key.pub).map { it.document.text } }
        assertEquals(emptyList(), Shared(carol).itemsOf(myAcc, me.key.pub), "Carol is no reader")
        click("Keys")
        ui.onNode(hasText("Bob") and hasClickAction()).performClick()
        click("Save")
        waitFor("Saved.")
        eventually("the new version is the app's only one", listOf(2)) { Shared(me).myItems(myAcc).map { it.version } }
        assertEquals(emptyList(), Shared(bob).itemsOf(myAcc, me.key.pub), "left out of the new version")

        // A shared document needs the rooms and posts tables: made from the Account tab.
        tab("Account")
        createKit(Kit.ROOMS)
        dismissNotice("Your rooms table is ready")
        createKit(Kit.POSTS)
        dismissNotice("Your posts table is ready")
        tab("Data")
        ui.onNode(hasTestTag(NEW_DOC_TAG)).scrolledTo().performClick()
        ui.onNode(hasSetTextAction() and hasText("Title")).performTextInput("Packing list")
        ui.onNode(hasText("Bob") and hasClickAction()).performClick()
        click("Create")
        waitFor("shared document · 2 members")
        ui.onNode(hasContentDescription("Edit") and hasClickAction()).performClick()
        ui.onNode(hasSetTextAction()).performTextInput("tent, stove")
        click("Save version")
        waitUntil("the version is saved", 120) {
            ui.onAllNodes(hasText("Version by You", substring = true)).fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodes(hasText(" · saving", substring = true)).fetchSemanticsNodes().isEmpty()
        }
        // Bob finds it in the app's rooms table and reads the version; his own shows in the app.
        val doc = poll("Bob is in the document") { Rooms(bob).roomsOf(listOf(myAcc))[myAcc]?.firstOrNull { it.kind == "doc" } }
        val state = Rooms(bob).state(myAcc, doc.room)
        assertEquals("Packing list", Rooms(bob).name(state, state.keys(bob.key, bobAcc)))
        assertEquals(RoomCrypto.KIND_DOC, poll("Bob reads the version") { textIn(bob, state, "tent, stove") }.message!!.kind)
        Rooms(bob).post(state, state.keys(bob.key, bobAcc), Document.text("tent, stove, map"), RoomCrypto.KIND_DOC)
        waitFor("tent, stove, map", seconds = 60)
        waitFor("Version by Bob", substring = true)
    }

    /** "I have recovery words" brings an account back; credits go to any address the chain takes;
     *  the network screen opens from the connection icon. */
    @Test
    fun recoveryWordsWalletAndNetwork() {
        val words = Bip39.generate()
        val me = funded(Key.fromMnemonic(words, 0))
        me.install(Kit.INBOX)
        val acc = accOf(me)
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
        tab("Account")
        waitFor("Anyone can send me requests")          // the inbox these words made
        waitFor("Ana, elsewhere")
        waitFor("a contact from my old phone")
        tab("Data")
        waitFor("Ana · notes from my old phone")        // the private profile, from the chain

        // The network: from the icon in the top bar, not a tab.
        ui.onNode(hasContentDescription("Network") and hasClickAction()).performClick()
        waitFor("Which network")
        waitFor("Connection")
        ui.onNode(hasContentDescription("Back") and hasClickAction()).performClick()
        waitFor("Profile and data")

        // A key that is not a point of the curve is still an address: only faucets refuse it.
        tab("Wallet")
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

    private fun restore(words: String) {
        connect()
        click("I have recovery words")
        ui.onNode(hasSetTextAction() and hasText("Recovery words")).performTextInput(words)
        click("Restore")
    }

    private fun enterAddress(address: String) {
        ui.onNode(hasTestTag(CUSTOM_NETWORK_TAG)).performClick()
        ui.onNode(hasSetTextAction() and hasText("Node address")).performTextReplacement(address)
        click("Connect")
    }

    /** The welcome screen says "1 node" or "3 nodes". */
    private fun nodesFound(): Boolean =
        ui.onAllNodes(textMatches(Regex("\\d+ nodes?"))).fetchSemanticsNodes().isNotEmpty()

    private fun tab(label: String) = ui.onNode(isSelectable() and hasText(label)).performClick()

    /** Press the button that makes table [k], once it shows and is enabled. */
    private fun createKit(k: Kit, seconds: Int = 60) {
        val m = hasTestTag(kitTag(k)) and isEnabled()
        waitUntil("the button that creates the ${k.table} table", seconds) { ui.onAllNodes(m).fetchSemanticsNodes().isNotEmpty() }
        // A notice from before (seconds old) may cover it, over the tab's lower part: swiped away,
        // as one does. Else the tap is the notice's (a minified run, faster, caught it).
        dismissNotices()
        ui.onNode(m).scrolledTo().performClick()
    }

    /** Swipe away the notice showing, if one does (one shows at a time). */
    private fun dismissNotices() {
        runCatching {
            val shown = ui.onAllNodes(isNotice, useUnmergedTree = true)
            if (shown.fetchSemanticsNodes().isNotEmpty()) shown[0].performSemanticsAction(SemanticsActions.Dismiss)
        }
    }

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

    private fun accOf(w: Wallet): Long = assertNotNull(w.account(), "no account").getLong("id")

    /** The messaging tables, as a raw client makes them: each kit's SQL, once. */
    private fun Wallet.install(vararg kits: Kit) {
        val acc = accOf(this)
        for (k in kits.toSet() - Kit.installed(this, acc)) assertEquals("ok", exec(k.sql, wait = true).getString("status"))
    }

    /** A post by [w] in room ([owner], [room]), sealed with the room's current key. */
    private fun post(w: Wallet, owner: Long, room: Long, text: String): JSONObject {
        val s = Rooms(w).state(owner, room)
        return Rooms(w).post(s, s.keys(w.key, accOf(w)), text.toByteArray()).second
    }

    /** The entry of the room's history that reads [text], as [w] reads it (null while none does). */
    private fun textIn(w: Wallet, s: RoomState, text: String): RoomEntry? {
        val now = Rooms(w).state(s.owner, s.room)
        return Rooms(w).read(now, now.keys(w.key, accOf(w))).firstOrNull { e ->
            val m = e.message ?: return@firstOrNull false
            val content = if (m.kind == RoomCrypto.KIND_DOC) runCatching { m.document.text }.getOrNull() else m.text
            content == text
        }
    }

    /** Ask the chain until [f] gives [want]: the app may use another node, a block behind this one. */
    private fun <T : Any> eventually(what: String, want: T, seconds: Int = 90, f: () -> T) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (true) {
            val last: Any = runCatching(f).fold({ it }, { it })
            if (last == want) return
            check(System.currentTimeMillis() < end) { "timed out after $seconds s: $what; want $want, last $last" }
            Thread.sleep(2000)
        }
    }

    /** How many posts of room ([owner], [room]) account [acc]'s table holds (anyone may count). */
    private fun countPosts(w: Wallet, acc: Long, owner: Long, room: Long): Long =
        w.readOnly("SELECT count(*) FROM schema_$acc.posts WHERE owner = $owner AND room = $room").single().getLong(0)

    private fun canonical(o: JSONObject): String =
        o.keys().asSequence().sorted().joinToString(",", "{", "}") { k -> JSONObject.quote(k) + ":" + JSONObject.quote(o.getString(k)) }

    /** The app's notifications, as Android shows them. */
    private fun notifications(): List<StatusBarNotification> =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(NotificationManager::class.java).activeNotifications.toList()

    private fun roomNotifications(owner: Long, room: Long) = notifications().filter { it.tag == Notifier.tag(roomKey(owner, room)) }

    /** As a tap on a notification. The app is not on screen: Android 14 on starts its screen only
     *  if the sender allows it. */
    private fun tap(intent: PendingIntent) {
        val options = if (Build.VERSION.SDK_INT >= 34) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()
        } else null
        intent.send(ApplicationProvider.getApplicationContext(), 0, null, null, null, null, options)
    }

    /** Wait until the button (or other clickable) with this text is on screen and enabled; click it. */
    private fun click(text: String, seconds: Int = 30) {
        val m = hasText(text) and hasClickAction() and isEnabled()
        waitUntil("an enabled \"$text\"", seconds) { ui.onAllNodes(m).fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodes(m)[0].scrolledTo().performClick()
    }

    /** Wait until one of these texts is on screen. */
    private fun waitFor(vararg texts: String, seconds: Int = 90, substring: Boolean = false) =
        waitUntil(texts.joinToString(" or ") { "\"$it\"" } + " on screen", seconds) {
            texts.any { ui.onAllNodes(hasText(it, substring = substring)).fetchSemanticsNodes().isNotEmpty() }
        }

    private fun waitUntil(what: String, seconds: Int, cond: () -> Boolean) {
        // The notices shown while waiting: one that says what went wrong shows for seconds only.
        val notices = linkedSetOf<String>()
        try {
            ui.waitUntil(seconds * 1000L) {
                runCatching {
                    ui.onAllNodes(isNotice, useUnmergedTree = true).fetchSemanticsNodes().forEach { notices += texts(it).joinToString(" ") }
                }
                cond()
            }
        } catch (e: ComposeTimeoutException) {
            // What was on screen instead: the texts of each window (the activity, a dialog).
            val screen = runCatching {
                ui.onAllNodes(isRoot()).fetchSemanticsNodes().joinToString("\n--- window\n") { texts(it).joinToString("\n") } +
                    ui.onAllNodes(isNotice, useUnmergedTree = true).fetchSemanticsNodes().joinToString("") {
                        "\n--- notice\n" + texts(it).joinToString("\n")
                    }
            }.getOrElse { "($it)" }
            val shown = if (notices.isEmpty()) "" else "\n--- notices shown meanwhile\n" + notices.joinToString("\n")
            throw AssertionError("timed out after $seconds s waiting for $what; on screen:\n$screen$shown", e)
        }
    }

    /** A snackbar: it announces itself and can be swiped away. */
    private val isNotice = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and
        SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)

    /** Wait for the notice that says [text]; swipe it away, as one does to reach what it covers. */
    private fun dismissNotice(text: String) {
        val notice = isNotice and hasAnyDescendant(hasText(text, substring = true))
        waitUntil("the notice \"$text\"", 120) { ui.onAllNodes(notice, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(notice, useUnmergedTree = true).performSemanticsAction(SemanticsActions.Dismiss)
        waitUntil("the notice \"$text\" gone", 10) { ui.onAllNodes(notice, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    /** Wait for the notice that says [text], and check that it leaves [button] uncovered: a notice
     *  takes the taps on what it covers while it shows. */
    private fun noticeLeavesClear(text: String, button: SemanticsMatcher) {
        val notice = isNotice and hasAnyDescendant(hasText(text, substring = true))
        waitUntil("the notice \"$text\"", 60) { ui.onAllNodes(notice, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val n = ui.onNode(notice, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val b = ui.onNode(button).fetchSemanticsNode().boundsInRoot
        assertFalse(n.overlaps(b), "the notice \"$text\" ($n) covers the button ($b)")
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
            runCatching { f() }.getOrNull()?.let { return it }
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
