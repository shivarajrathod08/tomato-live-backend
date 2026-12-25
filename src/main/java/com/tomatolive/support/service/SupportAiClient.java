package com.tomatolive.support.service;

import com.tomatolive.support.tools.OrderSupportTools;

public interface SupportAiClient {

    String answer(String question, OrderSupportTools tools);
}
