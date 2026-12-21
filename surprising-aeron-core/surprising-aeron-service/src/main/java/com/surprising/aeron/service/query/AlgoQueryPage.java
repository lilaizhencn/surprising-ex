package com.surprising.aeron.service.query;

/** 本次算法父单页的固定路由与响应槽，汇总父单及保留子单后再检查全局子单扫描量。 */
record AlgoQueryPage(
        long[] ids,
        long[] users,
        com.surprising.aeron.protocol.CoreProtocolModels.CoreAlgoOrderView[] views) {}
