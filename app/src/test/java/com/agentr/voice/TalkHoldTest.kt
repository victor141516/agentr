package com.agentr.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TalkHoldTest {
    private val hold = TalkHold(listOf("continúa", "Puedes continuar.", "¡ya está!"), 60_000, everyMessage = false)

    @Test fun releasedWhenItEndsInAPhrase() {
        assertTrue(hold.releasedBy("Quiero una app de notas. Continúa."))
        assertTrue(hold.releasedBy("y eso es todo, puedes continuar"))
        // As the transcription may write it.
        assertTrue(hold.releasedBy("CONTINUA"))
        assertTrue(hold.releasedBy("vale, ya esta"))
    }

    @Test fun aFewWordsAfterItAreFine() {
        assertTrue(hold.releasedBy("Continúa, por favor."))
        assertTrue(hold.releasedBy("Ya está, eso es todo."))
    }

    @Test fun aPhraseInsideTheMessageDoesNotCount() {
        assertFalse(hold.releasedBy("Cuando diga continúa el agente tiene que responder"))
        assertFalse(hold.releasedBy("El botón pone continúa y al tocarlo se abre otra pantalla"))
    }

    @Test fun onlyWholeWordsInOrder() {
        assertFalse(hold.releasedBy("la reunión continuaba"))
        assertFalse(hold.releasedBy("continuar puedes"))
        assertFalse(hold.releasedBy("puedes"))
        assertFalse(hold.releasedBy(""))
    }

    // The phrase may be split by a pause: the check is on everything said so far.
    @Test fun phraseSplitByAPause() {
        assertTrue(hold.releasedBy("Eso es todo. Puedes" + " " + "continuar."))
    }

    @Test fun phrasesWithoutWordsNeverRelease() {
        assertFalse(TalkHold(listOf("...", ""), 60_000, false).releasedBy("hola"))
    }
}
