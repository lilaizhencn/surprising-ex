package com.surprising.realtime.provider.export.model;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;

public record CommandStatisticsBucket(
        long minute, long user, CoreMessageType type, ResponseStatus status, CoreResultCode code) {}
