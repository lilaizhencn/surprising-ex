package com.surprising.aeron.config;

import com.surprising.aeron.protocol.CoreGuards;
import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.env.StandardEnvironment;

/** 可选实时传输配置。 */
@ConfigurationProperties(prefix = "surprising.realtime")
public record RealtimeConfiguration(@DefaultValue("") String channel, String directory,
        @DefaultValue("2101") int stream, @DefaultValue("") String controlChannel,
        @DefaultValue("2102") int controlStream) {
    public RealtimeConfiguration {
        channel = channel == null ? "" : channel.trim();
        controlChannel = controlChannel == null ? "" : controlChannel.trim();
        directory = directory == null ? CommonContext.getAeronDirectoryName() : directory.trim();
        CoreGuards.rejectIf(directory.isEmpty() || stream <= 0 || controlStream <= 0, "realtime directory and positive stream IDs are required");
        if (!channel.isEmpty()) ChannelUri.parse(channel);
        if (!controlChannel.isEmpty()) ChannelUri.parse(controlChannel);
        CoreGuards.rejectIf(channel.isEmpty() && !controlChannel.isEmpty(), "realtime control channel requires an output channel");
    }
    public static RealtimeConfiguration standalone() {
        return Binder.get(new StandardEnvironment())
                .bindOrCreate("surprising.realtime", Bindable.of(RealtimeConfiguration.class));
    }
}
