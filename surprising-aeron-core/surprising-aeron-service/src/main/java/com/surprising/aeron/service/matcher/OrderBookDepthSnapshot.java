package com.surprising.aeron.service.matcher;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView;
import java.util.List;

/** 一次订单簿初始化或读取所需的币对列表和盘口档位，交接后列表本身不再允许修改。 */
public record OrderBookDepthSnapshot(List<String> symbols, List<CoreBookLevelView> levels) {
    public OrderBookDepthSnapshot {
        CoreGuards.rejectIf(symbols == null || levels == null, "invalid book bootstrap snapshot");
        symbols = List.copyOf(symbols);
        levels = List.copyOf(levels);
    }
}
