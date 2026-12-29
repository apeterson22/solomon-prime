package com.solomonprime.edge.s6

import android.content.Context
import android.hardware.ConsumerIrManager

/**
 * Approval-gated IR Blaster controller for Samsung Galaxy S6 (SM-G920T, API 24).
 * Verifies ConsumerIrManager hardware, validates carrier frequency and pulse arrays,
 * and provides standard 38 kHz NEC TV presets (Roku / TCL / Hisense TVs discovered on LAN).
 */
class S6IrBlasterController(context: Context) {
    data class IrPreset(
        val id: String,
        val label: String,
        val carrierHz: Int,
        val patternMicros: IntArray,
    )

    private val irManager: ConsumerIrManager? =
        context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

    fun hasVerifiedIrEmitter(): Boolean = irManager?.hasIrEmitter() == true

    fun transmitApprovedPreset(
        adminApprovalId: String,
        reviewNote: String,
        carrierFrequencyHz: Int,
        patternMicros: IntArray,
    ): Boolean {
        require(hasVerifiedIrEmitter()) { "ConsumerIrManager emitter unavailable on this device." }
        require(adminApprovalId.isNotBlank()) { "Admin approval ID is required for IR transmission." }
        require(reviewNote.isNotBlank()) { "Non-empty operator review note is required." }
        require(carrierFrequencyHz in 20_000..60_000) { "IR carrier frequency out of safe bounds (20-60 kHz)." }
        require(patternMicros.size >= 2 && patternMicros.size % 2 == 0 && patternMicros.size <= 512) {
            "IR pattern must be an even-length array between 2 and 512 intervals."
        }
        var totalUs = 0
        for (us in patternMicros) {
            require(us in 50..100_000) { "IR pulse duration out of bounds (50-100000 us)." }
            totalUs += us
        }
        require(totalUs <= 2_000_000) { "IR pattern exceeds 2s transmission safety cap." }
        irManager?.transmit(carrierFrequencyHz, patternMicros)
        return true
    }

    fun transmitNamedPreset(
        preset: IrPreset,
        adminApprovalId: String,
        reviewNote: String,
    ): Boolean = transmitApprovedPreset(
        adminApprovalId = adminApprovalId,
        reviewNote = reviewNote,
        carrierFrequencyHz = preset.carrierHz,
        patternMicros = preset.patternMicros,
    )

    companion object {
        const val NEC_CARRIER_HZ = 38_000

        /**
         * Encodes a standard 32-bit NEC IR frame (16-bit address, 8-bit command, 8-bit inverted command)
         * into balanced mark/space microsecond pulses (68 intervals, ~68 ms total duration).
         */
        fun encodeNec38kHz(address16: Int, command8: Int): IntArray {
            val pulses = ArrayList<Int>(68)
            // NEC leader pulse: 9000 us mark, 4500 us space
            pulses.add(9000)
            pulses.add(4500)
            val invCmd = command8.inv() and 0xFF
            val bits = longArrayOf(
                (address16 and 0xFF).toLong(),
                ((address16 ushr 8) and 0xFF).toLong(),
                (command8 and 0xFF).toLong(),
                invCmd.toLong(),
            )
            for (byteVal in bits) {
                for (bit in 0 until 8) {
                    pulses.add(560) // mark
                    val isOne = ((byteVal ushr bit) and 1L) == 1L
                    pulses.add(if (isOne) 1690 else 560) // space
                }
            }
            // Trailing stop mark + final space to keep balanced even length
            pulses.add(560)
            pulses.add(38_000)
            return pulses.toIntArray()
        }

        // Standard Roku TV NEC IR codes (compatible with TCL & Hisense Roku TVs)
        val ROKU_TV_PRESETS: List<IrPreset> = listOf(
            IrPreset("roku_power", "TV POWER", NEC_CARRIER_HZ, encodeNec38kHz(0xC7EA, 0x17)),
            IrPreset("roku_home", "ROKU HOME", NEC_CARRIER_HZ, encodeNec38kHz(0xC7EA, 0x03)),
            IrPreset("roku_input", "HDMI INPUT", NEC_CARRIER_HZ, encodeNec38kHz(0xC7EA, 0x1E)),
            IrPreset("roku_vol_up", "VOL +", NEC_CARRIER_HZ, encodeNec38kHz(0xC7EA, 0x0F)),
            IrPreset("roku_vol_down", "VOL -", NEC_CARRIER_HZ, encodeNec38kHz(0xC7EA, 0x10)),
            IrPreset("roku_mute", "MUTE", NEC_CARRIER_HZ, encodeNec38kHz(0xC7EA, 0x20)),
        )
    }
}
