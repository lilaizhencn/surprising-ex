package com.surprising.aeron.config;

import com.surprising.aeron.protocol.CoreGuards;
import io.aeron.*;

/** 可选实时传输配置。 */
public record RealtimeConfiguration(
        String channel, String directory, int stream, String controlChannel, int controlStream) {
    public RealtimeConfiguration {
        channel = channel == null ? "" : channel.trim();
        controlChannel = controlChannel == null ? "" : controlChannel.trim();
        directory = directory == null ? CommonContext.getAeronDirectoryName() : directory.trim();
        CoreGuards.rejectIf(
                directory.isEmpty() || stream <= 0 || controlStream <= 0,
                "realtime directory and positive stream IDs are required");
        if (!channel.isEmpty()) ChannelUri.parse(channel);
        if (!controlChannel.isEmpty()) ChannelUri.parse(controlChannel);
        CoreGuards.rejectIf(
                channel.isEmpty() && !controlChannel.isEmpty(),
                "realtime control channel requires an output channel");
    }

    public static RealtimeConfiguration standalone() {
        return CoreConfigLoader.fromSystemProperties().realtimeConfiguration();
    }
}
