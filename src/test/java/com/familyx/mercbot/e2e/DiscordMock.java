package com.familyx.mercbot.e2e;

import net.dv8tion.jda.api.JDA;
import org.mockito.Mockito;
import org.mockito.internal.stubbing.defaultanswers.ReturnsEmptyValues;
import org.mockito.internal.util.reflection.GenericMetadataSupport;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.io.Serializable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A Discord that accepts everything and does nothing: every call returns a further mock of the
 * right type (so chains like {@code channel.sendMessageEmbeds(e).setComponents(r).complete()}
 * work), fluent setters return the action itself, queued actions never call back, and
 * {@code complete()} returns a mock result (ids are 0). Like Mockito's deep stubs, but it copes
 * with JDA's self-typed builders.
 */
public final class DiscordMock implements Answer<Object>, Serializable {

    private static final ReturnsEmptyValues EMPTY = new ReturnsEmptyValues();
    private final transient GenericMetadataSupport meta;
    private final transient Map<String, Object> children = new ConcurrentHashMap<>();

    /** For an action: what complete() returns (Member for retrieveMemberById, and so on). */
    private final transient Class<?> result;

    private DiscordMock(GenericMetadataSupport meta) {
        this(meta, null);
    }

    private DiscordMock(GenericMetadataSupport meta, Class<?> result) {
        this.meta = meta;
        this.result = result;
    }

    /** Any Discord object (an event, a member, a channel) that answers like the rest of this mock. */
    public static <T> T of(Class<T> type) {
        return Mockito.mock(type, Mockito.withSettings()
                .defaultAnswer(new DiscordMock(GenericMetadataSupport.inferFrom(type))));
    }

    public static JDA jda() {
        return Mockito.mock(JDA.class, Mockito.withSettings()
                .defaultAnswer(new DiscordMock(GenericMetadataSupport.inferFrom(JDA.class))));
    }

    /** The T of RestAction&lt;T&gt; that this mock (an action) produces, or null. */
    private static Class<?> restActionResult(Object mock) {
        Class<?> mocked = Mockito.mockingDetails(mock).getMockCreationSettings().getTypeToMock();
        org.springframework.core.ResolvableType rt = org.springframework.core.ResolvableType.forClass(mocked)
                .as(net.dv8tion.jda.api.requests.RestAction.class);
        return rt == org.springframework.core.ResolvableType.NONE ? null : rt.getGeneric(0).resolve();
    }

    @Override
    public Object answer(InvocationOnMock inv) throws Throwable {
        Method m = inv.getMethod();
        Class<?> declared = m.getReturnType();
        if (declared == void.class) {
            return null;
        }
        Type generic = m.getGenericReturnType();
        if (generic instanceof TypeVariable<?> tv) {
            Type bound = tv.getBounds()[0];
            Class<?> raw = bound instanceof Class<?> c ? c
                    : bound instanceof java.lang.reflect.ParameterizedType p ? (Class<?>) p.getRawType() : Object.class;
            if (raw != Object.class && raw.isInstance(inv.getMock())) {
                return inv.getMock(); // fluent builder: setComponents(…) and friends
            }
        }
        GenericMetadataSupport ret;
        Class<?> type;
        try {
            ret = meta.resolveGenericReturnType(m);
            type = ret.rawType();
        } catch (Exception e) {
            ret = null;
            type = declared;
        }
        if (declared == Object.class && m.getName().startsWith("complete")) {
            Class<?> t = result != null ? result : restActionResult(inv.getMock());
            if (t != null) {
                type = t;
                ret = null;
            }
        }
        if (type.isPrimitive() || type == String.class || Number.class.isAssignableFrom(type) || type == Boolean.class
                || type.isEnum() || Modifier.isFinal(type.getModifiers()) || type.isArray()
                || java.util.Optional.class == type || java.util.Collection.class.isAssignableFrom(type)
                || Map.class.isAssignableFrom(type) || java.util.stream.Stream.class.isAssignableFrom(type)
                || type == Object.class) {
            return EMPTY.answer(inv);
        }
        GenericMetadataSupport childMeta = ret;
        Class<?> childType = type;
        Class<?> childResult = null;
        if (net.dv8tion.jda.api.requests.RestAction.class.isAssignableFrom(childType)) {
            // e.g. CacheRestAction<Member>: remember Member for the child's complete().
            Class<?> owner = Mockito.mockingDetails(inv.getMock()).getMockCreationSettings().getTypeToMock();
            childResult = org.springframework.core.ResolvableType.forMethodReturnType(m, owner)
                    .as(net.dv8tion.jda.api.requests.RestAction.class).getGeneric(0).resolve();
        }
        Class<?> resultForChild = childResult;
        return children.computeIfAbsent(m.toGenericString(), k -> Mockito.mock(childType, Mockito.withSettings()
                .defaultAnswer(new DiscordMock(childMeta == null ? GenericMetadataSupport.inferFrom(childType) : childMeta,
                        resultForChild))));
    }
}
