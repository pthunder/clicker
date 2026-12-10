package dev.clicker.remote.ir

import android.content.Context
import android.hardware.ConsumerIrManager

/** Sends IR through Android's standard ConsumerIrManager (the RS90 has a built-in IR emitter). */
class IrBlaster(context: Context) {
    private val manager = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

    val available: Boolean get() = manager?.hasIrEmitter() == true

    fun send(signal: IrSignal) {
        val ir = manager ?: throw IllegalStateException("This device has no IR emitter")
        ir.transmit(signal.frequencyHz, signal.pattern)
    }
}

/** IR codes for the devices this remote knows. */
object IrCodes {
    /** LG TVs: NEC, address 0x04. */
    object LgTv {
        private const val ADDR = 0x04
        val power = Nec.encode(ADDR, 0x08)
        val powerOn = Nec.encode(ADDR, 0xC4)
        val powerOff = Nec.encode(ADDR, 0xC5)
        val volumeUp = Nec.encode(ADDR, 0x02)
        val volumeDown = Nec.encode(ADDR, 0x03)
        val mute = Nec.encode(ADDR, 0x09)
        val input = Nec.encode(ADDR, 0x0B)
        val up = Nec.encode(ADDR, 0x40)
        val down = Nec.encode(ADDR, 0x41)
        val left = Nec.encode(ADDR, 0x07)
        val right = Nec.encode(ADDR, 0x06)
        val ok = Nec.encode(ADDR, 0x44)
        val back = Nec.encode(ADDR, 0x28)
        val home = Nec.encode(ADDR, 0x7C)
        val settings = Nec.encode(ADDR, 0x43)
    }

    /**
     * Denon soundbars (RC-1230 / RC-1236 / DHT-S216 remotes, Flipper-IRDB SoundBars/Denon):
     * Kaseikyo, address "52 54 32 00". Listed as working for the DHT-C210 but not yet confirmed.
     */
    object DenonSoundbar {
        private val ADDR = Kaseikyo.flipperHex("52 54 32 00")
        val power = Kaseikyo.encode(ADDR, 0x83)
        val volumeUp = Kaseikyo.encode(ADDR, 0x84)
        val volumeDown = Kaseikyo.encode(ADDR, 0x85)
        val mute = Kaseikyo.encode(ADDR, 0x86)
    }

    /**
     * Yamaha AV receivers: NEC address 0x7A (main zone). Used only when the receiver can't be
     * reached over Wi-Fi. Not yet confirmed on the TSR-7850.
     */
    object Yamaha {
        private const val ADDR = 0x7A
        val power = Nec.encode(ADDR, 0x1F)
        val powerOn = Nec.encode(ADDR, 0x1D)
        val standby = Nec.encode(ADDR, 0x1E)
        val volumeUp = Nec.encode(ADDR, 0x1A)
        val volumeDown = Nec.encode(ADDR, 0x1B)
        val mute = Nec.encode(ADDR, 0x1C)
    }

    /** Xbox One / Series (the Xbox Media Remote; Flipper-IRDB Consoles/Microsoft): extended NEC, address 0xD880. */
    object Xbox {
        private const val ADDR = 0xD880
        val power = Nec.encode(ADDR, 0x2F)
        val up = Nec.encode(ADDR, 0x1E)
        val down = Nec.encode(ADDR, 0x1F)
        val left = Nec.encode(ADDR, 0x20)
        val right = Nec.encode(ADDR, 0x21)
        val a = Nec.encode(ADDR, 0x66)
        val b = Nec.encode(ADDR, 0x65)
        val home = Nec.encode(ADDR, 0x64)
        val menu = Nec.encode(ADDR, 0x6F)
        val view = Nec.encode(ADDR, 0x22)
        val playPause = Nec.encode(ADDR, 0x70)
        val fastForward = Nec.encode(ADDR, 0x14)
        val rewind = Nec.encode(ADDR, 0x15)
    }

    /** Panasonic DP-UB820 Blu-ray player (Flipper-IRDB Blu-Ray/Panasonic_DPUB820): Kaseikyo. */
    object PanasonicBluray {
        private val PLAYBACK = Kaseikyo.flipperHex("B0 02 20 00")
        private val MENUS = Kaseikyo.flipperHex("B0 02 20 01")
        private val NAV = Kaseikyo.flipperHex("B0 02 20 02")
        private val EXTRA = Kaseikyo.flipperHex("B1 02 20 01")
        val power = Kaseikyo.encode(PLAYBACK, 0x3D0)
        val eject = Kaseikyo.encode(PLAYBACK, 0x010)
        val play = Kaseikyo.encode(PLAYBACK, 0x0A0)
        val pause = Kaseikyo.encode(PLAYBACK, 0x060)
        val stop = Kaseikyo.encode(PLAYBACK, 0x000)
        val fastForward = Kaseikyo.encode(PLAYBACK, 0x050)
        val rewind = Kaseikyo.encode(PLAYBACK, 0x040)
        val home = Kaseikyo.encode(MENUS, 0x170)
        val back = Kaseikyo.encode(NAV, 0x010)
        val ok = Kaseikyo.encode(NAV, 0x020)
        val up = Kaseikyo.encode(NAV, 0x050)
        val down = Kaseikyo.encode(NAV, 0x060)
        val left = Kaseikyo.encode(NAV, 0x070)
        val right = Kaseikyo.encode(NAV, 0x080)
        val topMenu = Kaseikyo.encode(NAV, 0x1B0)
        val popUp = Kaseikyo.encode(EXTRA, 0x100)
    }
}
