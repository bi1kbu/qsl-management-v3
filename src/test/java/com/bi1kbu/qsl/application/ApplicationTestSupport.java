package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.CardOperations;

final class ApplicationTestSupport {
    private ApplicationTestSupport() { }

    static CardOperations cards(QslMaintenance maintenance) {
        var cards = new CardOperations(maintenance);
        cards.indexesReady();
        return cards;
    }

    static ApplicationOperations operations() {
        var maintenance = new QslMaintenance();
        return new ApplicationOperations(maintenance, cards(maintenance));
    }
}
