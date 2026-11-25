package app.speaker.dictate

import android.content.Context
import android.view.View

/**
 * The floating character on the bubble window. BubbleService only talks to this API, so any character can be shown:
 * [BoyView] (the free, code-drawn guy in the green hoodie) or [MayaView] (premium, drawn from Maya's artwork).
 */
abstract class CharacterBubble(context: Context) : View(context) {

    enum class Mode { VIBING, LISTENING, THINKING }

    /** VIBING = idle, LISTENING = dictating (laptop open), THINKING = AI is working. */
    abstract var mode: Mode

    /** Mic level says the user is talking (drives typing). */
    abstract var speaking: Boolean

    /** Mirror so the character leans on the right edge and faces left. */
    abstract var faceLeft: Boolean

    /** New words arrived: keep typing for a moment even if the level detector missed it. */
    abstract fun nudge()

    /** Restart the idle animation (tap, drag, state change). */
    abstract fun wake()

    /** Store previews: no long idle loops. */
    open var still = false
}

/** The characters users can pick in the app's Characters card. */
object Characters {
    class Info(val id: String, val name: String, val tagline: String, val premium: Boolean, val price: String = "")

    val CLASSIC = Info("classic", "Classic", "The original: green hoodie, headphones, laptop", premium = false)
    val MAYA = Info("maya", "Maya", "Hand-drawn art: round glasses, vest and tie", premium = true, price = "₹299/month")

    val ALL = listOf(CLASSIC, MAYA)

    fun byId(id: String?) = ALL.firstOrNull { it.id == id } ?: CLASSIC

    /**
     * Premium characters are unlocked for everyone while this is in testing. Before selling them, replace this with
     * a Google Play Billing check (subscription "maya", ₹299/month) and keep a "Restore purchase" option.
     */
    const val PREMIUM_UNLOCKED_FOR_TESTING = true

    fun unlocked(info: Info) = !info.premium || PREMIUM_UNLOCKED_FOR_TESTING

    fun create(ctx: Context, id: String?): CharacterBubble = when (byId(id).id) {
        MAYA.id -> MayaView(ctx)
        else -> BoyView(ctx)
    }
}
