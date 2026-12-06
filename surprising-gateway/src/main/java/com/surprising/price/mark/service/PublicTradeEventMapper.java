package com.surprising.price.mark.service;

import com.surprising.gateway.provider.support.PublicTradeDecimals;
import com.surprising.price.api.model.PriceApiModels.PerpTradeEvent;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceEncoding;
import com.surprising.trading.api.model.TradingApiModels.PublicTradeEvent;
import com.surprising.trading.api.utils.Guards;
import org.springframework.stereotype.Service;

@Service("markPricePublicTradeEventMapper")
public class PublicTradeEventMapper {
    private final MarkPriceEncodingService encodingService;

    public PublicTradeEventMapper(MarkPriceEncodingService encodingService) {
        this.encodingService = encodingService;
    }

    public PerpTradeEvent toPerpTradeEvent(PublicTradeEvent event) {
        PublicTradeDecimals.validate(event);
        MarkPriceEncoding encoding = encodingService.currentEncoding(event.instrumentId());
        return new PerpTradeEvent(
                event.instrumentId(),
                event.tradeId(),
                event.sequence(),
                event.eventTime(),
                PublicTradeDecimals.toDecimal(
                        event.priceTicks(), encoding.priceTickUnits(), encoding.quoteScaleUnits()),
                PublicTradeDecimals.toDecimal(
                        event.quantitySteps(),
                        encoding.quantityStepUnits(),
                        encoding.baseScaleUnits()),
                Guards.enumName(event.takerSide()));
    }
}
