// This file is not MIT licensed
package dev.kviklet.kviklet.proxy.postgres.messages

import java.nio.ByteBuffer

// Finds the message boundaries in the server's byte stream and reports each message type. Only the
// five-byte header is looked at: bodies (result rows, mostly) are skipped without being buffered,
// so a message of any size costs nothing beyond the relay itself.
class ServerMessageScanner {
    private val header = ByteArray(5)
    private var headerBytes = 0
    private var bodyBytesLeft = 0

    fun scan(chunk: ByteArray, onMessage: (type: Char) -> Unit) {
        var position = 0
        while (position < chunk.size) {
            if (bodyBytesLeft > 0) {
                val skipped = minOf(bodyBytesLeft, chunk.size - position)
                position += skipped
                bodyBytesLeft -= skipped
                continue
            }
            header[headerBytes++] = chunk[position++]
            if (headerBytes == header.size) {
                headerBytes = 0
                val type = header[0].toInt().toChar()
                // The length counts itself but not the type byte
                val length = ByteBuffer.wrap(header, 1, 4).int
                if (length < 4) {
                    throw InvalidServerMessageException("Invalid length $length for server message of type '$type'")
                }
                bodyBytesLeft = length - 4
                onMessage(type)
            }
        }
    }
}

class InvalidServerMessageException(message: String) : Exception(message)
