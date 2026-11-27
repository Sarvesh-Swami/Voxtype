package app.speaker.dictate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Voice commands: "go ahead" detection, the offline rules and reading the AI's JSON. Run: gradlew testDebugUnitTest */
class VoiceCommandsTest {

    // ---------------- "go ahead" ----------------

    @Test fun goAheadAtTheEnd() {
        assertEquals("set an alarm for 6:30", CommandWords.beforeGoAhead("set an alarm for 6:30 go ahead"))
        assertEquals("set an alarm for 6:30", CommandWords.beforeGoAhead("set an alarm for 6:30, go ahead."))
        assertEquals("open YouTube", CommandWords.beforeGoAhead("open YouTube okay go ahead"))
        assertEquals("open YouTube", CommandWords.beforeGoAhead("open YouTube go ahead please"))
        assertEquals("", CommandWords.beforeGoAhead("go ahead"))
    }

    @Test fun goAheadInTheMiddleIsJustWords() {
        assertNull(CommandWords.beforeGoAhead("I told him to go ahead with the plan"))
        assertNull(CommandWords.beforeGoAhead("set a timer"))
        assertNull(CommandWords.beforeGoAhead("go ahead and call me"))
    }

    // ---------------- alarms ----------------

    @Test fun alarms() {
        assertEquals(VoiceAction.Alarm(6, 30), VoiceCommands.rules("set an alarm for 6:30 am"))
        assertEquals(VoiceAction.Alarm(18, 30), VoiceCommands.rules("Set an alarm for 6:30 p.m."))
        assertEquals(VoiceAction.Alarm(7, 0), VoiceCommands.rules("wake me up at 7 am"))
        assertEquals(VoiceAction.Alarm(0, 15), VoiceCommands.rules("set alarm at 12:15 am"))
        assertEquals(VoiceAction.Alarm(21, 0), VoiceCommands.rules("alarm at 21:00"))
        assertEquals(VoiceAction.Alarm(6, 30), VoiceCommands.rules("set an alarm for 630 am"))
        // No am/pm: the next 6:30 from now, morning or evening.
        val a = VoiceCommands.rules("set an alarm for 6:30") as VoiceAction.Alarm
        assertTrue(a.hour == 6 || a.hour == 18)
        assertEquals(30, a.minute)
    }

    // ---------------- timers ----------------

    @Test fun timers() {
        assertEquals(VoiceAction.Timer(600), VoiceCommands.rules("set a timer for 10 minutes"))
        assertEquals(VoiceAction.Timer(5400), VoiceCommands.rules("timer 1 hour 30 minutes"))
        assertEquals(VoiceAction.Timer(300), VoiceCommands.rules("start a five minute timer"))
        assertEquals(VoiceAction.Timer(45), VoiceCommands.rules("set a timer for 45 seconds"))
        assertEquals(VoiceAction.Timer(5400), VoiceCommands.rules("set a timer for an hour and a half"))
        assertEquals(VoiceAction.Timer(5400), VoiceCommands.rules("set a timer for one and a half hours"))
        assertEquals(VoiceAction.Timer(150), VoiceCommands.rules("timer for 2 and a half minutes"))
        assertNull(VoiceCommands.rules("set a timer")) // how long? the AI asks / says so
    }

    // ---------------- the rest ----------------

    @Test fun appsSearchNavigation() {
        assertEquals(VoiceAction.OpenApp("youtube"), VoiceCommands.rules("Open YouTube"))
        assertEquals(VoiceAction.OpenApp("spotify"), VoiceCommands.rules("launch the Spotify app"))
        assertEquals(VoiceAction.Search("pizza near me"), VoiceCommands.rules("search for pizza near me"))
        assertEquals(VoiceAction.Search("the weather"), VoiceCommands.rules("google the weather"))
        assertEquals(VoiceAction.Navigate("office"), VoiceCommands.rules("navigate to the office"))
        assertEquals(VoiceAction.Navigate("mg road"), VoiceCommands.rules("take me to MG Road"))
    }

    @Test fun musicFlashlightSettings() {
        assertEquals(VoiceAction.Media("pause"), VoiceCommands.rules("pause the music"))
        assertEquals(VoiceAction.Media("play"), VoiceCommands.rules("play"))
        assertEquals(VoiceAction.Media("next"), VoiceCommands.rules("next song"))
        assertEquals(VoiceAction.Media("previous"), VoiceCommands.rules("previous track"))
        assertEquals(VoiceAction.Flashlight(true), VoiceCommands.rules("turn on the flashlight"))
        assertEquals(VoiceAction.Flashlight(false), VoiceCommands.rules("turn the torch off"))
        assertEquals(VoiceAction.Flashlight(true), VoiceCommands.rules("flashlight on"))
        assertEquals(VoiceAction.SettingsPanel("wifi"), VoiceCommands.rules("turn on wifi"))
        assertEquals(VoiceAction.SettingsPanel("bluetooth"), VoiceCommands.rules("open bluetooth settings"))
        assertEquals(VoiceAction.SettingsPanel("volume"), VoiceCommands.rules("open volume"))
    }

    @Test fun callsAndWhatsApp() {
        assertEquals(VoiceAction.Call("mom"), VoiceCommands.rules("call Mom"))
        assertEquals(VoiceAction.Call("rahul sharma"), VoiceCommands.rules("phone Rahul Sharma now"))
        assertEquals(VoiceAction.Call("98765 43210"), VoiceCommands.rules("dial 98765 43210"))
        assertEquals(VoiceAction.WhatsApp("mom", "I'm on my way"),
            VoiceCommands.rules("send a WhatsApp to Mom saying I'm on my way"))
        assertEquals(VoiceAction.WhatsApp("rahul", "I'm running late"),
            VoiceCommands.rules("tell Rahul on WhatsApp that I'm running late"))
        assertEquals(VoiceAction.WhatsApp("priya", "Happy birthday"),
            VoiceCommands.rules("message Priya on WhatsApp saying happy birthday"))
        assertEquals(VoiceAction.WhatsApp("mom", "Call me when you're free"),
            VoiceCommands.rules("WhatsApp Mom saying call me when you're free"))
        // No "saying" / "that": where the name ends is unclear, so the AI decides.
        assertNull(VoiceCommands.rules("WhatsApp Mom I'll be late"))
    }

    @Test fun aiCallsAndWhatsApp() {
        assertEquals(VoiceAction.Call("Mom"), VoiceCommands.parseAi("""{"action":"call","contact":"Mom"}"""))
        assertEquals(VoiceAction.WhatsApp("Mom", "I'll be late"),
            VoiceCommands.parseAi("""{"action":"whatsapp","contact":"Mom","message":"I'll be late"}"""))
        assertTrue(VoiceCommands.parseAi("""{"action":"whatsapp","contact":"Mom"}""") is VoiceAction.Unknown)
    }

    @Test fun numbersSaidAloud() {
        assertEquals("9876543210", Contacts.spokenNumber("98765 43210"))
        assertEquals("+919876543210", Contacts.spokenNumber("+91 98765-43210"))
        assertNull(Contacts.spokenNumber("Mom"))
        assertNull(Contacts.spokenNumber("123"))
    }

    private fun at(daysAhead: Int, hour: Int, minute: Int = 0): Long = java.util.Calendar.getInstance().apply {
        add(java.util.Calendar.DAY_OF_YEAR, daysAhead)
        set(java.util.Calendar.HOUR_OF_DAY, hour); set(java.util.Calendar.MINUTE, minute)
        set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis

    @Test fun calendar() {
        assertEquals(VoiceAction.CalendarEvent("Meeting with Rahul", at(1, 15)),
            VoiceCommands.rules("add a meeting with Rahul tomorrow at 3"))
        assertEquals(VoiceAction.CalendarEvent("Dentist appointment", at(0, 10, 30)),
            VoiceCommands.rules("schedule a dentist appointment today at 10:30 am"))
        assertEquals(VoiceAction.CalendarEvent("Lunch with Priya and Sam", at(1, 13)),
            VoiceCommands.rules("book lunch with priya and sam tomorrow at 1 pm"))
        // "on <weekday>": the next one (a week ahead if it's today)
        val friday = VoiceCommands.rules("add a meeting on friday at 4 pm") as VoiceAction.CalendarEvent
        val c = java.util.Calendar.getInstance().apply { timeInMillis = friday.start }
        assertEquals(java.util.Calendar.FRIDAY, c.get(java.util.Calendar.DAY_OF_WEEK))
        assertEquals(16, c.get(java.util.Calendar.HOUR_OF_DAY))
        assertTrue(friday.start > System.currentTimeMillis())
        // No time, or not an event: left to the AI / other rules
        assertNull(VoiceCommands.rules("add a meeting tomorrow"))
        assertEquals("today", VoiceCommands.whenText(at(0, 9)).substringBefore(' '))
        assertEquals("tomorrow", VoiceCommands.whenText(at(1, 9)).substringBefore(' '))
    }

    @Test fun aiCalendar() {
        val e = VoiceCommands.parseAi("""{"action":"calendar","title":"Team sync","start":"2030-01-15T09:30","minutes":30}""")
            as VoiceAction.CalendarEvent
        assertEquals("Team sync", e.title)
        assertEquals(30, e.minutes)
        assertTrue(VoiceCommands.parseAi("""{"action":"calendar","title":"X","start":"next week"}""") is VoiceAction.Unknown)
    }

    @Test fun replies() {
        assertEquals(VoiceAction.Reply("rahul", "I'll call you later"), VoiceCommands.rules("reply to Rahul saying I'll call you later"))
        assertEquals(VoiceAction.Reply("mom", "On my way"), VoiceCommands.rules("reply to Mom: on my way"))
        assertEquals(VoiceAction.Reply("priya", "Sounds good"), VoiceCommands.rules("respond to Priya, sounds good"))
        assertNull(VoiceCommands.rules("respond to Priya that sounds good")) // the AI decides
        assertEquals(VoiceAction.Reply(null, "Ok see you soon"), VoiceCommands.rules("reply saying ok see you soon"))
        // Where the name ends is a guess here: left to the AI.
        assertNull(VoiceCommands.rules("reply to Rahul I'm busy with work"))
        assertNull(VoiceCommands.rules("reply to Rahul I think that works for me"))
        assertEquals(VoiceAction.Reply("Rahul", "I'm busy"), VoiceCommands.parseAi("""{"action":"reply","contact":"Rahul","message":"I'm busy"}"""))
        assertEquals(VoiceAction.Reply(null, "Ok"), VoiceCommands.parseAi("""{"action":"reply","contact":"","message":"Ok"}"""))
    }

    @Test fun longNamesAreNotGuessed() {
        assertNull(VoiceCommands.rules("send a WhatsApp to the guy from the gym that we need to reschedule"))
        assertEquals(VoiceAction.WhatsApp("rahul sharma", "I'm late"), VoiceCommands.rules("send a WhatsApp to Rahul Sharma saying I'm late"))
    }

    @Test fun autoReplyOn() {
        assertEquals(VoiceAction.AutoReplyOn("studying", 120),
            VoiceCommands.rules("I'm studying for the next 2 hours, auto reply"))
        assertEquals(VoiceAction.AutoReplyOn("doing study", 120),
            VoiceCommands.rules("I am busy doing study for 2 hours turn on auto reply"))
        assertEquals(VoiceAction.AutoReplyOn("in a meeting", 90),
            VoiceCommands.rules("I'm in a meeting for an hour and a half, auto-reply"))
        assertEquals(VoiceAction.AutoReplyOn("driving", null), VoiceCommands.rules("auto reply I'm driving"))
        assertEquals(VoiceAction.AutoReplyOn("at the gym", 45), VoiceCommands.rules("I'm at the gym for 45 minutes, set auto reply"))
        // "until 5 pm": minutes from now to the next 5 pm
        val until = VoiceCommands.rules("I'm busy in a meeting until 5 pm") as VoiceAction.AutoReplyOn
        assertEquals("in a meeting", until.reason)
        assertTrue(until.minutes != null && until.minutes!! in 1..(24 * 60))
    }

    @Test fun autoReplyOff() {
        for (p in listOf("stop auto reply", "turn off the auto-reply", "I'm back", "i am back", "I'm free now")) {
            assertEquals(p, VoiceAction.AutoReplyOff, VoiceCommands.rules(p))
        }
    }

    @Test fun autoReplyMessageSpeaksForTheUser() {
        assertEquals("This is an automated message: I'm busy studying right now and will reach out to you as soon as possible.",
            AutoReply.message("studying"))
        assertEquals("This is an automated message: I'm busy in a meeting right now and will reach out to you as soon as possible.",
            AutoReply.message("busy in a meeting"))
        assertEquals("This is an automated message: I'm busy right now and will reach out to you as soon as possible.",
            AutoReply.message(""))
    }

    @Test fun aiAutoReply() {
        assertEquals(VoiceAction.AutoReplyOn("studying", 120), VoiceCommands.parseAi("""{"action":"auto_reply","reason":"studying","minutes":120}"""))
        assertEquals(VoiceAction.AutoReplyOn("driving", null), VoiceCommands.parseAi("""{"action":"auto_reply","reason":"driving","minutes":0}"""))
        assertEquals(VoiceAction.AutoReplyOff, VoiceCommands.parseAi("""{"action":"auto_reply_off"}"""))
    }

    @Test fun timerStillWorksWithTheSharedDurationParser() {
        assertEquals(VoiceAction.Timer(600), VoiceCommands.rules("set a timer for 10 minutes"))
        assertEquals(5400, VoiceCommands.durationSeconds("for an hour and a half"))
        assertEquals(0, VoiceCommands.durationSeconds("for a while"))
    }

    @Test fun roastCommands() {
        assertEquals(VoiceAction.RoastMode(true), VoiceCommands.rules("roast mode on"))
        assertEquals(VoiceAction.RoastMode(true), VoiceCommands.rules("turn on roast mode"))
        assertEquals(VoiceAction.RoastMode(false), VoiceCommands.rules("Roast mode off."))
        assertEquals(VoiceAction.RoastMode(false), VoiceCommands.rules("turn off the roast mode"))
        assertEquals(VoiceAction.RoastListAdd(listOf("Rahul", "Anshu")), VoiceCommands.rules("add Rahul and Anshu to the roast list"))
        assertEquals(VoiceAction.RoastListAdd(listOf("Rahul Sharma", "Priya", "Sam")), VoiceCommands.rules("put rahul sharma, priya and sam on my roast list"))
        assertEquals(VoiceAction.RoastListRemove(listOf("Rahul")), VoiceCommands.rules("remove Rahul from the roast list"))
        assertEquals(VoiceAction.RoastListClear, VoiceCommands.rules("clear the roast list"))
        assertEquals(VoiceAction.RoastListShow, VoiceCommands.rules("who's on the roast list"))
        // Not a calendar event, not a WhatsApp message
        assertTrue(VoiceCommands.rules("add Anshu to the roast list") is VoiceAction.RoastListAdd)
    }

    @Test fun aiRoastCommands() {
        assertEquals(VoiceAction.RoastMode(true), VoiceCommands.parseAi("""{"action":"roast_mode","on":true}"""))
        assertEquals(VoiceAction.RoastListAdd(listOf("Rahul", "Anshu")), VoiceCommands.parseAi("""{"action":"roast_list_add","names":["Rahul","Anshu"]}"""))
        assertTrue(VoiceCommands.parseAi("""{"action":"roast_list_add","names":[]}""") is VoiceAction.Unknown)
    }

    @Test fun roastListMatchesWhatsAppNames() {
        val list = listOf("Rahul", "Anshu Sehar")
        assertTrue(AutoReply.onRoastList(list, "Rahul"))
        assertTrue(AutoReply.onRoastList(list, "Rahul Sharma"))   // first name on the list
        assertTrue(AutoReply.onRoastList(list, "anshu sehar"))
        assertTrue(!AutoReply.onRoastList(list, "Rahulkumar"))     // not a word match
        assertTrue(!AutoReply.onRoastList(list, "Mom"))
        assertTrue(!AutoReply.onRoastList(emptyList(), "Rahul"))
        assertTrue(AutoReply.FALLBACK_ROASTS.all { it.length in 10..200 })
    }

    @Test fun fiveRoastsAndTheLastOneSaysSo() {
        assertEquals(5, AutoReply.MAX_ROASTS)
        assertEquals("You again?", AutoReply.roastText("You again? ", 1))
        assertEquals("You again?", AutoReply.roastText("You again?", 4))
        val last = AutoReply.roastText("Legend says you're still typing.", 5)
        assertTrue(last.startsWith("Legend says you're still typing."))
        assertTrue(last.endsWith(AutoReply.FINAL_LINE))
        assertTrue(AutoReply.FINAL_LINE.contains("AI credits"))
    }

    @Test fun freeFormIsLeftToTheAi() {
        assertNull(VoiceCommands.rules("remind me to buy milk when I get home"))
        assertNull(VoiceCommands.rules("what's the weather like"))
        assertNull(VoiceCommands.rules("I need to finish the report"))
    }

    // ---------------- the AI's reply ----------------

    @Test fun aiReplies() {
        assertEquals(VoiceAction.Alarm(7, 15), VoiceCommands.parseAi("""{"action":"alarm","hour":7,"minute":15,"label":""}"""))
        assertEquals(VoiceAction.Timer(90), VoiceCommands.parseAi("```json\n{\"action\":\"timer\",\"seconds\":90}\n```"))
        assertEquals(VoiceAction.OpenApp("Instagram"), VoiceCommands.parseAi("""Sure: {"action":"open_app","app":"Instagram"}"""))
        assertEquals(VoiceAction.Media("next"), VoiceCommands.parseAi("""{"action":"media","command":"next"}"""))
        assertTrue(VoiceCommands.parseAi("""{"action":"alarm","hour":25}""") is VoiceAction.Unknown)
        assertTrue(VoiceCommands.parseAi("""{"action":"send_email","to":"x"}""") is VoiceAction.Unknown)
        assertTrue(VoiceCommands.parseAi("I can't help with that") is VoiceAction.Unknown)
        assertEquals(VoiceAction.Unknown("I can't send emails yet"),
            VoiceCommands.parseAi("""{"action":"unknown","reason":"I can't send emails yet"}"""))
    }
}
