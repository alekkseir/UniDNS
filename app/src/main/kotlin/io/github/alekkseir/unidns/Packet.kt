package io.github.alekkseir.unidns

// Only the virtual resolver's /32 is routed to the TUN. IPv6 data stays on the device network.
class Packet private constructor(val port: Int, val query: ByteArray) {
    companion object {
        const val LOCAL = "10.77.0.1"
        const val DNS = "10.77.0.2"
        const val MTU = 8192
        private val client = byteArrayOf(10, 77, 0, 1)
        private val server = byteArrayOf(10, 77, 0, 2)

        private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) * 256 + (this[i+1].toInt() and 255)
        private fun ByteArray.put(i: Int, value: Int) {
            this[i] = (value ushr 8).toByte()
            this[i+1] = value.toByte()
        }

        fun read(b: ByteArray, size: Int): Packet? {
            if (size !in 40..minOf(b.size, MTU) || b[0].toInt() != 0x45 || b[9].toInt() != 17) return null
            if (b.word(2) != size || b.word(6) and 0x3fff != 0 || b.word(24) != size - 20) return null
            if (b.word(22) != 53 || b.word(20) == 0) return null
            if (!b.copyOfRange(12, 16).contentEquals(client) || !b.copyOfRange(16, 20).contentEquals(server)) return null
            return Packet(b.word(20), b.copyOfRange(28, size))
        }
    }

    fun response(data: ByteArray): ByteArray {
        require(data.size <= MTU - 28)
        val b = ByteArray(28 + data.size)
        b[0] = 0x45
        b.put(2, b.size)
        b[8] = 64
        b[9] = 17
        server.copyInto(b, 12)
        client.copyInto(b, 16)
        var sum = (0 until 20 step 2).sumOf { b.word(it) }
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        b.put(10, sum.inv())
        b.put(20, 53)
        b.put(22, port)
        b.put(24, data.size + 8)
        // A zero UDP checksum is permitted for IPv4.
        data.copyInto(b, 28)
        return b
    }
}
