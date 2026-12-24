package com.marrow.mc264;

import java.util.Objects;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Typed Minecraft {@code 26.4.1} custom-payload carrier for Marrow mod network channels.
 *
 * @param type registered channel payload type
 * @param data raw payload bytes (bounded by {@link #MAX_PAYLOAD_BYTES})
 */
public record MarrowPayload(Type<MarrowPayload> type, byte[] data) implements CustomPacketPayload {
    /** Matches Minecraft 26.4.1 {@code ClientboundCustomPayloadPacket.MAX_PAYLOAD_SIZE} (1 MiB). */
    public static final int MAX_PAYLOAD_BYTES = 1024 * 1024;
    /** Matches Minecraft 26.4.1 {@code ServerboundCustomPayloadPacket.MAX_PAYLOAD_SIZE} (32,767 B). */
    public static final int MAX_C2S_PAYLOAD_BYTES = 32_767;

    public MarrowPayload {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(data, "data");
        if (data.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Payload exceeds " + MAX_PAYLOAD_BYTES + " bytes: " + data.length);
        }
    }

    /** Creates a {@link Type} for a namespaced channel ID such as {@code "marrow:net"}. */
    public static Type<MarrowPayload> typeFor(String channelId) {
        return new Type<>(Identifier.parse(channelId));
    }

    /** Creates a bounded {@link StreamCodec} capped at {@link #MAX_PAYLOAD_BYTES} (S2C, 1 MiB). */
    public static StreamCodec<FriendlyByteBuf, MarrowPayload> codecFor(Type<MarrowPayload> type) {
        return codecFor(type, MAX_PAYLOAD_BYTES);
    }

    /**
     * Creates a bounded {@link StreamCodec} reading and writing the remaining payload bytes,
     * enforcing {@code maxBytes} before allocating the destination {@code byte[]}.
     */
    public static StreamCodec<FriendlyByteBuf, MarrowPayload> codecFor(Type<MarrowPayload> type, int maxBytes) {
        Objects.requireNonNull(type, "type");
        if (maxBytes < 0 || maxBytes > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(
                "maxBytes must be in [0, " + MAX_PAYLOAD_BYTES + "]: " + maxBytes
            );
        }
        return CustomPacketPayload.codec(
            (payload, buf) -> {
                byte[] data = payload.data();
                if (data.length > maxBytes) {
                    throw new IllegalArgumentException(
                        "Outgoing payload exceeds " + maxBytes + " bytes: " + data.length
                    );
                }
                buf.writeBytes(data);
            },
            buf -> {
                int len = buf.readableBytes();
                if (len < 0 || len > maxBytes) {
                    throw new IllegalArgumentException("Incoming payload exceeds " + maxBytes + " bytes: " + len);
                }
                byte[] bytes = new byte[len];
                buf.readBytes(bytes);
                return new MarrowPayload(type, bytes);
            }
        );
    }
}
