package dev.indla.island.engine

import dev.indla.island.model.ActionRole
import dev.indla.island.model.AppRule
import dev.indla.island.model.CallState
import dev.indla.island.model.IslandItem
import dev.indla.island.model.ItemKind
import dev.indla.island.model.LiveContent
import dev.indla.island.model.MessageLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationParserTest {
    private val parser = NotificationParser()

    private fun show(raw: dev.indla.island.model.RawNotification): IslandItem {
        val result = parser.parse(raw, AppRule(raw.packageName, show = true))
        assertTrue("expected Show, got $result", result is ParseResult.Show)
        return (result as ParseResult.Show).item
    }

    private fun skip(raw: dev.indla.island.model.RawNotification): SkipReason {
        val result = parser.parse(raw, AppRule(raw.packageName, show = true))
        assertTrue("expected Skip, got $result", result is ParseResult.Skip)
        return (result as ParseResult.Skip).reason
    }

    @Test
    fun whatsAppDirect_readsMessagingStyle() {
        val item = show(Fixtures.whatsAppDirect(count = 2))
        assertEquals(ItemKind.MESSAGE, item.kind)
        assertEquals("Priya Rao", item.title)
        assertEquals("2 new", item.glance)
        assertEquals("com.whatsapp|priya", item.avatarKey)
        assertEquals(listOf("Hey!", "See you at 7?"), item.lines.map { it.text })
        assertEquals("Priya Rao", item.lines.last().sender)
        assertEquals(0, item.replyAction?.index)
    }

    @Test
    fun singleMessage_glanceIsSenderFirstName() {
        assertEquals("Priya", show(Fixtures.whatsAppDirect(count = 1)).glance)
    }

    @Test
    fun instagramGroup_collapsesRepeatedReels() {
        val item = show(Fixtures.instagramGroupReels())
        assertEquals("Weekend plans", item.title)
        assertEquals(
            listOf(
                MessageLine("Meera", "Where are we going?", "ig|Meera"),
                MessageLine("Arpit + 2", "sent 5 reels", "ig|Arpit", count = 5),
            ),
            item.lines,
        )
    }

    @Test
    fun telegram_collapsesPhotosByMimeType_andKeepsLastThreeLines() {
        val item = show(Fixtures.telegramPhotos())
        assertEquals(listOf("sent 2 photos", "lol look at these"), item.lines.map { it.text })
        assertEquals("Sam", item.lines.first().sender)
    }

    @Test
    fun unreadCount_resetsAfterUsersOwnReply() {
        val item = show(Fixtures.telegramAfterMyReply())
        assertEquals("Sam", item.glance)
        assertEquals(listOf("one", "two", "ok", "three"), item.lines.map { it.text })
        assertEquals("You", item.lines[2].sender)
    }

    @Test
    fun gmail_isGenericWithBigText() {
        val item = show(Fixtures.gmail())
        assertEquals(ItemKind.GENERIC, item.kind)
        assertEquals("Flight confirmation", item.title)
        assertTrue(item.lines.single().text.startsWith("Your booking ABC123 is confirmed. Check-in"))
        assertNull(item.replyAction)
        assertEquals(listOf("Archive", "Reply"), item.actions.map { it.title })
    }

    @Test
    fun redactedOtp_showsHiddenByAndroid_neverBlank() {
        val item = show(Fixtures.otpSmsRedacted())
        assertEquals(ItemKind.HIDDEN_BY_ANDROID, item.kind)
        assertEquals("Messages", item.title)
        assertEquals("Hidden by Android", item.glance)
        assertTrue(item.actions.isEmpty())
    }

    @Test
    fun localizedRedactionMarker_isDetected() {
        val german = NotificationParser(setOf("Vertrauliche Benachrichtigungsinhalte ausgeblendet"))
        val raw = Fixtures.otpSmsRedacted().copy(text = "Vertrauliche Benachrichtigungsinhalte ausgeblendet")
        assertTrue(german.isRedacted(raw))
        assertTrue(!parser.isRedacted(raw))
    }

    @Test
    fun mediaNotifications_areLeftToMediaSession() {
        assertEquals(SkipReason.MEDIA_SESSION, skip(Fixtures.spotifyNowPlaying()))
        assertEquals(SkipReason.MEDIA_SESSION, skip(Fixtures.youtubeMusic()))
    }

    @Test
    fun ongoingDialerCall_isLiveWithTimer() {
        val item = show(Fixtures.phoneCall())
        assertEquals(ItemKind.CALL, item.kind)
        val call = item.live as LiveContent.Call
        assertEquals(CallState.ONGOING, call.state)
        assertEquals(7_500L, call.startedAtMs)
        assertEquals(ActionRole.HANG_UP, item.actions.single().role)
    }

    @Test
    fun callStyleIncoming_usesExtrasActions() {
        val item = show(Fixtures.incomingCallStyle())
        assertEquals(CallState.INCOMING, (item.live as LiveContent.Call).state)
        assertEquals("Incoming", item.glance)
        assertEquals(listOf(ActionRole.DECLINE, ActionRole.ANSWER), item.actions.map { it.role })
        assertEquals(ActionRole.ANSWER_INDEX, item.actions.last().index)
    }

    @Test
    fun callStyleOngoing_ignoresStaleAnswerAndDeclineExtras() {
        val ongoing = Fixtures.incomingCallStyle().copy(
            callType = NotificationParser.CALL_TYPE_ONGOING,
            callCanDecline = true,
            callCanAnswer = true,
            callCanHangUp = true,
            text = "Ongoing video call",
            chronometerBase = 8_000,
        )
        val item = show(ongoing)
        assertEquals(CallState.ONGOING, (item.live as LiveContent.Call).state)
        assertEquals(listOf(ActionRole.HANG_UP), item.actions.map { it.role })
        assertEquals(ActionRole.HANG_UP_INDEX, item.actions.single().index)
    }

    @Test
    fun callStyleIncoming_ignoresStaleHangUpExtra() {
        val incoming = Fixtures.incomingCallStyle().copy(callCanHangUp = true)
        val item = show(incoming)
        assertEquals(listOf(ActionRole.DECLINE, ActionRole.ANSWER), item.actions.map { it.role })
    }

    @Test
    fun callStyleOngoing_withoutHangUpExtra_fallsBackToHangUpAction() {
        val ongoing = Fixtures.incomingCallStyle().copy(
            callType = NotificationParser.CALL_TYPE_ONGOING,
            callCanDecline = true,
            callCanAnswer = true,
            callCanHangUp = false,
            actions = listOf(
                dev.indla.island.model.RawAction(0, "Decline"),
                dev.indla.island.model.RawAction(1, "Answer"),
                dev.indla.island.model.RawAction(2, "Hang up"),
            ),
        )
        val item = show(ongoing)
        assertEquals(listOf(ActionRole.HANG_UP), item.actions.map { it.role })
        assertEquals(2, item.actions.single().index)
    }

    @Test
    fun legacyOngoingCall_filtersOutAnswerAndDeclineWhenHangUpPresent() {
        val ongoing = Fixtures.phoneCall().copy(
            actions = listOf(
                dev.indla.island.model.RawAction(0, "Decline"),
                dev.indla.island.model.RawAction(1, "Answer"),
                dev.indla.island.model.RawAction(2, "Hang up"),
            ),
        )
        val item = show(ongoing)
        assertEquals(CallState.ONGOING, (item.live as LiveContent.Call).state)
        assertEquals(listOf(ActionRole.HANG_UP), item.actions.map { it.role })
    }

    @Test
    fun deliveriesRidesAndDownloads_areProgress() {
        val food = show(Fixtures.foodDeliveryProgress())
        assertEquals(ItemKind.PROGRESS, food.kind)
        assertEquals(0.4f, (food.live as LiveContent.Progress).fraction!!, 0.001f)
        assertEquals("the ETA says more than the percentage", "12 min", food.glance)
        assertEquals(ItemKind.PROGRESS, show(Fixtures.cabRide()).kind)
        assertEquals("Arriving in 12 min", (show(Fixtures.cabRide()).live as LiveContent.Progress).status)
    }

    @Test
    fun aDownloadWithTimeLeft_isNotADelivery() {
        val live = show(Fixtures.downloadProgress(45)).live as LiveContent.Progress
        assertEquals(null, live.tracking)
    }

    @Test
    fun ongoingWithoutProgress_isSkipped() {
        val fgs = Fixtures.gmail().copy(ongoing = true, category = null)
        assertEquals(SkipReason.ONGOING, skip(fgs))
        assertEquals(SkipReason.SYSTEM_CATEGORY, skip(Fixtures.gmail().copy(category = "service")))
    }

    @Test
    fun emptyNotification_isSkipped() {
        assertEquals(SkipReason.EMPTY, skip(Fixtures.gmail().copy(title = null, text = null, bigText = null)))
    }

    @Test
    fun contentHash_isStableForSameContent_andChangesWithIt() {
        val a = show(Fixtures.whatsAppDirect())
        val b = show(Fixtures.whatsAppDirect().copy(postTime = 99_999))
        val c = show(Fixtures.whatsAppDirect(count = 3))
        assertEquals(a.contentHash, b.contentHash)
        assertTrue(a.contentHash != c.contentHash)
    }

    @Test
    fun mediaText_variantsAreRecognised() {
        fun kind(text: String) = parser.mediaKind(dev.indla.island.model.RawMessage(text, 0, null))
        assertEquals(NotificationParser.MediaKind.REEL, kind("Sent a reel"))
        assertEquals(NotificationParser.MediaKind.REEL, kind("sent you a reel."))
        assertEquals(NotificationParser.MediaKind.PHOTO, kind("📷 Photo"))
        assertEquals(NotificationParser.MediaKind.VOICE, kind("🎤 Voice message"))
        assertEquals(NotificationParser.MediaKind.STICKER, kind("Sticker"))
        assertNull(kind("I sent a reel yesterday, did you see it?"))
    }

    @Test
    fun clockTimer_isLiveCountdown() {
        val item = show(Fixtures.clockTimer())
        assertEquals(ItemKind.TIMER, item.kind)
        val timer = item.live as LiveContent.Timer
        assertEquals("Timer", timer.label)
        assertEquals("14:04", timer.staticTime)
        assertTrue(timer.countDown)
        assertEquals(listOf("Pause", "Add 1 minute"), item.actions.map { it.title })
        assertEquals(listOf(ActionRole.PAUSE, ActionRole.NORMAL), item.actions.map { it.role })
    }

    @Test
    fun zomato_ongoingWithoutProgress_isTrackedWithItsEta() {
        val item = show(Fixtures.zomatoOnTheWay())
        val live = item.live as LiveContent.Progress
        assertEquals(dev.indla.island.model.Tracking.FOOD, live.tracking)
        assertEquals("12 min", live.eta)
        assertEquals("12 min", item.glance)
        assertEquals("Arriving in 12 mins", live.status)
        assertEquals(listOf("Call rider"), item.actions.map { it.title })
    }

    @Test
    fun instamart_keepsItsProgress() {
        val live = show(Fixtures.instamartPacking()).live as LiveContent.Progress
        assertEquals(dev.indla.island.model.Tracking.FOOD, live.tracking)
        assertEquals(0.3f, live.fraction!!, 0.001f)
        assertEquals("9 min", live.eta)
    }

    @Test
    fun redbus_isABus_withItsDistance() {
        val live = show(Fixtures.redbusTracking()).live as LiveContent.Progress
        assertEquals(dev.indla.island.model.Tracking.BUS, live.tracking)
        assertEquals("3.2 km", live.eta)
    }

    @Test
    fun uber_withAClock_isARide_notATimer() {
        val item = show(Fixtures.uberArriving())
        assertEquals(ItemKind.PROGRESS, item.kind)
        val live = item.live as LiveContent.Progress
        assertEquals(dev.indla.island.model.Tracking.RIDE, live.tracking)
        assertEquals("3 min", live.eta)
    }

    @Test
    fun maps_isNavigation_notAnEmptyProgressBar() {
        val item = show(Fixtures.mapsNavigation())
        val nav = item.live as LiveContent.Progress
        assertTrue(nav.navigation)
        assertEquals("110 m", item.title)
        assertEquals("110 m", item.glance)
        assertEquals("100 Ft Rd / Seethamma Rd", nav.status)
        assertEquals("9 min · 3.8 km · 16:41 ETA", nav.eta)
        assertEquals(listOf("Exit navigation"), item.actions.map { it.title })
    }

    @Test
    fun recorder_countsUp_asARecording() {
        val item = show(Fixtures.vivoRecorder())
        assertEquals(ItemKind.TIMER, item.kind)
        val rec = item.live as LiveContent.Timer
        assertTrue(rec.recording)
        assertFalse("a recording's length counts up, never -0:16", rec.countDown)
    }

    @Test
    fun pausedTimer_keepsTheAppsText() {
        val timer = show(Fixtures.clockTimer(running = false)).live as LiveContent.Timer
        assertNull(timer.baseMs)
        assertEquals("14:04", timer.staticTime)
    }
}
