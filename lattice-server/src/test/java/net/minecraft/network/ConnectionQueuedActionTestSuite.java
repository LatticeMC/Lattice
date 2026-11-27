package net.minecraft.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.netty.channel.ChannelFutureListener;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.minecraft.network.protocol.Packet;
import org.junit.jupiter.api.Test;

class ConnectionQueuedActionTestSuite {
    private static final Class<?> ACTION_TYPE = actionType();
    private static final Constructor<?> ACTION_CONSTRUCTOR = actionConstructor();
    private static final Method TRY_MARK_CONSUMED = actionMethod("tryMarkConsumed");
    private static final Method IS_CONSUMED = actionMethod("isConsumed");

    @Test
    void queuedActionsHaveIndependentOneWayConsumptionState() {
        Consumer<Connection> first = action(connection -> {});
        Consumer<Connection> second = action(connection -> {});

        assertFalse(isConsumed(first));
        assertFalse(isConsumed(second));
        assertTrue(tryMarkConsumed(first));
        assertTrue(isConsumed(first));
        assertFalse(tryMarkConsumed(first));
        assertFalse(isConsumed(second));
        assertTrue(tryMarkConsumed(second));
        assertTrue(isConsumed(second));
        assertFalse(tryMarkConsumed(second));
    }

    @Test
    @SuppressWarnings("unchecked")
    void packetActionsCanClaimTheirInheritedConsumptionState() throws ReflectiveOperationException {
        Class<?> packetActionType = Class.forName("net.minecraft.network.Connection$PacketSendAction");
        Constructor<?> constructor = packetActionType.getDeclaredConstructor(Packet.class, ChannelFutureListener.class, boolean.class);
        constructor.setAccessible(true);
        Consumer<Connection> action = (Consumer<Connection>) constructor.newInstance(mock(Packet.class), null, true);

        assertFalse(isConsumed(action));
        assertTrue(tryMarkConsumed(action));
        assertTrue(isConsumed(action));
        assertFalse(tryMarkConsumed(action));
    }

    @Test
    void concurrentConsumersExecuteTheDelegateOnlyOnce() throws Exception {
        int consumers = 8;
        AtomicInteger executions = new AtomicInteger();
        Consumer<Connection> action = action(connection -> executions.incrementAndGet());
        CountDownLatch ready = new CountDownLatch(consumers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(consumers);
        List<Future<Boolean>> claims = new ArrayList<>();
        try {
            for (int i = 0; i < consumers; i++) {
                claims.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    boolean claimed = tryMarkConsumed(action);
                    assertTrue(isConsumed(action));
                    if (claimed) {
                        action.accept(null);
                    }
                    return claimed;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            int successfulClaims = 0;
            for (Future<Boolean> claim : claims) {
                if (claim.get(10, TimeUnit.SECONDS)) {
                    successfulClaims++;
                }
            }

            assertEquals(1, successfulClaims);
            assertEquals(1, executions.get());
            assertTrue(isConsumed(action));
            assertFalse(tryMarkConsumed(action));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void reentrantDelegateObservesTheClaimAndCannotClaimAgain() {
        AtomicInteger executions = new AtomicInteger();
        AtomicReference<Consumer<Connection>> queued = new AtomicReference<>();
        Consumer<Connection> action = action(connection -> {
            assertTrue(isConsumed(queued.get()));
            assertFalse(tryMarkConsumed(queued.get()));
            executions.incrementAndGet();
        });
        queued.set(action);

        assertTrue(tryMarkConsumed(action));
        action.accept(null);

        assertEquals(1, executions.get());
        assertFalse(tryMarkConsumed(action));
    }

    @Test
    void delegateFailurePropagatesAndLeavesTheActionConsumed() {
        RuntimeException failure = new IllegalStateException("queued action failure");
        Consumer<Connection> action = action(connection -> {
            throw failure;
        });

        assertTrue(tryMarkConsumed(action));
        assertSame(failure, assertThrows(IllegalStateException.class, () -> action.accept(null)));
        assertTrue(isConsumed(action));
        assertFalse(tryMarkConsumed(action));
    }

    private static Class<?> actionType() {
        try {
            return Class.forName("net.minecraft.network.Connection$WrappedConsumer");
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Constructor<?> actionConstructor() {
        try {
            Constructor<?> constructor = ACTION_TYPE.getDeclaredConstructor(Consumer.class);
            constructor.setAccessible(true);
            return constructor;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Method actionMethod(String name) {
        try {
            Method method = ACTION_TYPE.getDeclaredMethod(name);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static Consumer<Connection> action(Consumer<Connection> delegate) {
        try {
            return (Consumer<Connection>) ACTION_CONSTRUCTOR.newInstance(delegate);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static boolean tryMarkConsumed(Consumer<Connection> action) {
        return invokeBoolean(TRY_MARK_CONSUMED, action);
    }

    private static boolean isConsumed(Consumer<Connection> action) {
        return invokeBoolean(IS_CONSUMED, action);
    }

    private static boolean invokeBoolean(Method method, Consumer<Connection> action) {
        try {
            return (boolean) method.invoke(action);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }
}
