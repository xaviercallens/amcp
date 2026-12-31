package io.amcp.testing;

import io.amcp.core.Event;
import io.amcp.messaging.EventBroker;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Builds an {@link EventBroker.EventSubscriber} with a unique id from a lambda. */
final class TestSubscriber {
    
    private TestSubscriber() {
    }
    
    static EventBroker.EventSubscriber of(Function<Event, CompletableFuture<Void>> handler) {
        String id = "test-subscriber-" + UUID.randomUUID();
        return new EventBroker.EventSubscriber() {
            @Override
            public CompletableFuture<Void> handleEvent(Event event) {
                return handler.apply(event);
            }
            
            @Override
            public String getSubscriberId() {
                return id;
            }
        };
    }
}
