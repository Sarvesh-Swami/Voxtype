package app.speaker.dictate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for what already worked before voice commands: note commands, starting a note, wake-word matching.
 * Run: gradlew testDebugUnitTest
 */
class ExistingFeaturesTest {

    // ---------------- ending a note ----------------

    @Test fun saveCommands() {
        assertEquals(NoteCommands.Command.SAVE, NoteCommands.find("save it")?.command)
        assertEquals(NoteCommands.Command.SAVE, NoteCommands.find("okay save it")?.command)
        assertEquals("buy milk tomorrow", NoteCommands.find("buy milk tomorrow, save it")?.before)
        assertEquals(NoteCommands.Command.SAVE, NoteCommands.find("save the note please")?.command)
        assertEquals(NoteCommands.Command.SAVE, NoteCommands.find("store the note")?.command)
    }

    @Test fun cancelCommands() {
        for (p in listOf("cancel", "cancel the note", "okay, cancel the note", "forget it", "no, forget it.", "discard this", "scrap that")) {
            assertEquals(p, NoteCommands.Command.CANCEL, NoteCommands.find(p)?.command)
        }
        assertEquals("this is wrong,", NoteCommands.find("this is wrong, delete this note")?.before)
    }

    @Test fun normalSpeechDoesNotEndANote() {
        for (p in listOf(
            "the old plan is wrong, scrap that.", "I keep meaning to buy it but I forget it.", "files to delete it later",
            "remember to store that", "cancel my gym membership", "I need to cancel the meeting", "save the file",
            "we should discard this approach", "set an alarm for 6 go ahead",
        )) assertNull(p, NoteCommands.find(p))
    }

    // ---------------- starting a note ----------------

    @Test fun noteStarters() {
        assertEquals("buy milk", NoteCommands.noteStart("take a note buy milk"))
        assertEquals("call mom", NoteCommands.noteStart("okay take a note, call mom"))
        assertEquals("pick up keys", NoteCommands.noteStart("make a note pick up keys"))
        assertEquals("groceries", NoteCommands.noteStart("new note groceries"))
        assertEquals("the code is 42", NoteCommands.noteStart("note this down the code is 42"))
        assertEquals("", NoteCommands.noteStart("take notes"))
    }

    @Test fun ordinaryOpeningsAreNotNotes() {
        for (p in listOf("Note that the office is closed Friday", "Write a note to the landlord about the leak",
            "Note this is important", "Make an appointment for Monday", "set an alarm for 7")) {
            assertNull(p, NoteCommands.noteStart(p))
        }
        assertFalse(NoteCommands.mayStartNote("Note that the office"))
        assertTrue(NoteCommands.mayStartNote("take a"))
    }

    @Test fun wakeNoteWordsDropTakeANote() {
        assertEquals("buy milk", WakePhrase.noteWords("take a note buy milk"))
        assertEquals("buy milk", WakePhrase.noteWords("tekan out buy milk")) // misheard "take a note"
        assertEquals("", WakePhrase.noteWords("taken out"))
        assertEquals("take out the trash", WakePhrase.noteWords("take out the trash"))
        assertEquals("set an alarm for 7 go ahead", WakePhrase.noteWords("set an alarm for 7 go ahead"))
    }

    // ---------------- wake word ----------------

    @Test fun wakeWordMatches() {
        for (heard in listOf("hey Voxy", "hey foxy", "hey boxy", "a voxy", "hi voxi", "hey proxy")) {
            assertNotNull(heard, WakePhrase.find("Hey Voxy", heard))
        }
        assertEquals("take a note buy milk", WakePhrase.find("Hey Voxy", "Hey, Voxy take a note buy milk")?.rest)
        assertEquals("set a timer for 5 minutes go ahead", WakePhrase.find("Hey Spidey", "hey spidy set a timer for 5 minutes go ahead")?.rest)
    }

    @Test fun normalSpeechIsNotTheWakeWord() {
        for (heard in listOf("hey rocky", "hey folks", "hey buddy", "remind me to drink water", "okay so I am typing", "take a note")) {
            assertNull(heard, WakePhrase.find("Hey Voxy", heard))
        }
    }

    @Test fun recordedSpellings() {
        val spellings = listOf("hey spidy", "he spidey", "hey spidey", "hai spy").filter(WakePhrase::usableSpelling)
        assertEquals(listOf("hey spidy", "he spidey", "hey spidey"), spellings)
        assertEquals("buy milk", WakePhrase.find("Hey Zuzu", "hey zoo zoo buy milk", listOf("hey zoo zoo"))?.rest)
        assertNull(WakePhrase.find("Hey Zuzu", "hey zoo zoo"))
        for (p in listOf("a spy", "hey you", "hey google")) assertFalse(p, WakePhrase.usableSpelling(p))
    }
}
