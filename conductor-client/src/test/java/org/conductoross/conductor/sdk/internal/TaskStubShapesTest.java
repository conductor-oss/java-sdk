/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.sdk.internal;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.conductoross.conductor.sdk.internal.otherpackage.FarBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shapes of task class a stub is made for, and of the methods a stub sends to the engine:
 * each kind of parameter and return type, classes and interfaces, inherited and generic methods.
 * The engine here is a recorder: it keeps each command and returns the value the test gives it.
 */
class TaskStubShapesTest {

    public record Order(String item, int quantity) {}

    public static class Primitives {
        @WorkerTask("shape_mixed")
        public int mixed(
                @InputParam("a") long a,
                @InputParam("b") double b,
                @InputParam("c") int c,
                @InputParam("d") boolean d,
                @InputParam("e") char e,
                @InputParam("f") byte f,
                @InputParam("g") short g,
                @InputParam("h") float h,
                @InputParam("s") String s,
                @InputParam("last") long last) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_long")
        public long aLong() {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_double")
        public double aDouble() {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_float")
        public float aFloat() {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_boolean")
        public boolean aBoolean() {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_char")
        public char aChar() {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_byte")
        public byte aByte() {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_short")
        public short aShort() {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_void")
        public void nothing(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_array")
        public int[] array(@InputParam("ids") String[] ids, @InputParam("grid") long[][] grid) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_list")
        public List<Order> list(@InputParam("orders") List<Order> orders) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_varargs")
        public String varargs(@InputParam("prefix") String prefix, @InputParam("rest") String... rest) {
            throw new AssertionError("the real method ran");
        }
    }

    public interface Remote {
        @WorkerTask("shape_remote")
        String fetch(@InputParam("id") String id);

        default String label() {
            return "a default method";
        }
    }

    public abstract static class AbstractTasks {
        protected AbstractTasks(String required) {
            throw new AssertionError("the constructor ran");
        }

        @WorkerTask("shape_abstract")
        public abstract int count(@InputParam("key") String key);
    }

    public static class Base<T> {
        @WorkerTask("shape_base")
        public String handle(@InputParam("item") T item) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_echo")
        public T echo(@InputParam("item") T item) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_inherited")
        public String inherited(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_guarded")
        protected String guarded(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }

        @WorkerTask("shape_packaged")
        String packaged(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }

        protected String notATask() {
            throw new AssertionError("the real method ran");
        }

        public final String fixed() {
            return "final methods stay";
        }

        public static String util() {
            return "static methods stay";
        }
    }

    /** Overrides a generic method: the compiler adds a bridge method {@code handle(Object)}. */
    public static class Typed extends Base<Order> {
        @Override
        @WorkerTask("shape_typed")
        public String handle(@InputParam("item") Order item) {
            throw new AssertionError("the real method ran");
        }
    }

    public static class WithIdentity implements Function<String, String> {
        @WorkerTask("shape_identity")
        public String run(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }

        @Override
        public String apply(String s) {
            throw new AssertionError("the real method ran");
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof WithIdentity;
        }

        @Override
        public int hashCode() {
            return 42;
        }

        @Override
        public String toString() {
            return "its own toString";
        }
    }

    /** Not public, with a public subclass: the compiler adds a bridge {@code bridged(String)} to the subclass. */
    static class NotPublicBase {
        @WorkerTask("shape_bridged")
        public String bridged(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }
    }

    public static class Exposed extends NotPublicBase {
        /** An overload, not an override. */
        @WorkerTask("shape_overload")
        public String bridged(@InputParam("text") CharSequence text) {
            throw new AssertionError("the real method ran");
        }
    }

    public static class ExposedOnly extends NotPublicBase {}

    /** Not public, between a public class and the class that declares the task. */
    static class NotPublicMiddle extends NotPublicBase {}

    public static class ExposedLeaf extends NotPublicMiddle {}

    /** Not public, and overrides a generic method: the public subclass gets a bridge for each of the two. */
    static class NotPublicTyped extends Base<Order> {
        @Override
        @WorkerTask("shape_not_public_typed")
        public String handle(@InputParam("item") Order item) {
            throw new AssertionError("the real method ran");
        }
    }

    public static class ExposedTyped extends NotPublicTyped {}

    public interface Handler<T> {
        String handle(T item);
    }

    public static class HandlerImpl {
        @WorkerTask("shape_handler_impl")
        public String handle(@InputParam("item") String item) {
            throw new AssertionError("the real method ran");
        }
    }

    /** The compiler adds a bridge {@code handle(Object)} that calls {@code handle(String)} of the superclass. */
    public static class HandlerTasks extends HandlerImpl implements Handler<String> {}

    public interface Getter {
        Object get();
    }

    public static class GetterImpl {
        @WorkerTask("shape_getter_impl")
        public String get() {
            throw new AssertionError("the real method ran");
        }
    }

    /** The compiler adds a bridge {@code Object get()} that calls {@code String get()} of the superclass. */
    public static class GetterTasks extends GetterImpl implements Getter {}

    public interface RemoteMore extends Remote {
        @WorkerTask("shape_more")
        String more(@InputParam("id") String id);
    }

    public abstract static class Partial implements Remote {}

    public interface Top {
        @WorkerTask("shape_top")
        String pick(@InputParam("id") String id);
    }

    public interface Left extends Top {
        @Override
        @WorkerTask("shape_left")
        String pick(@InputParam("id") String id);
    }

    /** {@code Top} comes first, and {@code Left} is the more specific of the two. */
    public interface Diamond extends Top, Left {}

    public interface NotATask {
        String same(String id);
    }

    public interface ATask {
        @WorkerTask("shape_same")
        String same(@InputParam("id") String id);
    }

    public interface Both extends NotATask, ATask {}

    public static class Wide {
        @WorkerTask("shape_wide")
        public Object get(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }
    }

    /** A narrower return type: the compiler adds a bridge {@code Object get(String)}. */
    public static class Narrow extends Wide {
        @Override
        @WorkerTask("shape_narrow")
        public String get(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }
    }

    public static class Near extends FarBase {}

    public abstract static sealed class Closed permits Permitted {
        @WorkerTask("shape_closed")
        public abstract String run(@InputParam("id") String id);
    }

    public abstract static non-sealed class Permitted extends Closed {}

    public static class FirstUse {
        @WorkerTask("shape_first_use")
        public String run(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }
    }

    private static class Hidden {
        @WorkerTask("shape_hidden")
        public String run(@InputParam("id") String id) {
            throw new AssertionError("the real method ran");
        }
    }

    private final List<Command> commands = new ArrayList<>();
    private Object result;

    /** Binds an engine that keeps each command and returns {@code result}. */
    private void returning(Object result) {
        this.result = result;
        Engine.CURRENT.set((Engine) Proxy.newProxyInstance(
                Engine.class.getClassLoader(), new Class<?>[] {Engine.class}, (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    if (!method.getName().equals("call")) {
                        throw new AssertionError("unexpected " + method);
                    }
                    commands.add((Command) args[0]);
                    return this.result;
                }));
    }

    @AfterEach
    void unbind() {
        Engine.CURRENT.remove();
    }

    @Test
    void eachKindOfParameterReachesTheEngineInOrder() {
        returning(7);
        int out = TaskStubs.stub(Primitives.class)
                .mixed(1L << 40, 2.5, 3, true, 'x', (byte) 4, (short) 5, 6.5f, "s", Long.MIN_VALUE);
        assertEquals(7, out);
        Command command = commands.get(0);
        assertEquals("shape_mixed", command.name);
        assertArrayEquals(
                new Object[] {1L << 40, 2.5, 3, true, 'x', (byte) 4, (short) 5, 6.5f, "s", Long.MIN_VALUE},
                command.args);
        assertEquals(
                List.of("a", "b", "c", "d", "e", "f", "g", "h", "s", "last"), List.copyOf(command.input.keySet()));
        assertEquals(Primitives.class, command.method.getDeclaringClass());
        assertEquals("mixed", command.method.getName());
    }

    @Test
    void eachPrimitiveReturnTypeIsUnboxed() {
        Primitives stub = TaskStubs.stub(Primitives.class);
        returning(1L << 40);
        assertEquals(1L << 40, stub.aLong());
        returning(2.5);
        assertEquals(2.5, stub.aDouble());
        returning(6.5f);
        assertEquals(6.5f, stub.aFloat());
        returning(true);
        assertTrue(stub.aBoolean());
        returning('x');
        assertEquals('x', stub.aChar());
        returning((byte) 4);
        assertEquals((byte) 4, stub.aByte());
        returning((short) 5);
        assertEquals((short) 5, stub.aShort());
        assertEquals(
                List.of("shape_long", "shape_double", "shape_float", "shape_boolean", "shape_char", "shape_byte",
                        "shape_short"),
                commands.stream().map(c -> c.name).toList());
    }

    /** As a {@code java.lang.reflect.Proxy} does: the engine gives a value of the return type. */
    @Test
    void aPrimitiveReturnTypeWithNoValueFails() {
        returning(null);
        assertThrows(NullPointerException.class, () -> TaskStubs.stub(Primitives.class).aLong());
    }

    /** As a {@code java.lang.reflect.Proxy} does: the engine gives a value of the return type. */
    @Test
    void aValueOfAnotherTypeThanTheReturnTypeFails() {
        Primitives stub = TaskStubs.stub(Primitives.class);
        returning(7);
        assertThrows(ClassCastException.class, stub::aLong);
        returning("text");
        assertThrows(ClassCastException.class, () -> stub.list(List.of()));
    }

    @Test
    void aVoidMethodSchedulesTheTaskAndDropsTheValue() {
        returning("ignored");
        TaskStubs.stub(Primitives.class).nothing("id-1");
        assertEquals("shape_void", commands.get(0).name);
        assertArrayEquals(new Object[] {"id-1"}, commands.get(0).args);
    }

    @Test
    void arraysListsAndVarargsPassAsTheyAre() {
        Primitives stub = TaskStubs.stub(Primitives.class);
        int[] ints = {1, 2};
        String[] ids = {"a"};
        long[][] grid = {{1L}};
        returning(ints);
        assertSame(ints, stub.array(ids, grid));
        assertSame(ids, commands.get(0).args[0]);
        assertSame(grid, commands.get(0).args[1]);

        List<Order> orders = List.of(new Order("book", 1));
        returning(orders);
        assertSame(orders, stub.list(orders));
        assertSame(orders, commands.get(1).args[0]);

        returning("joined");
        assertEquals("joined", stub.varargs("p", "x", "y"));
        assertEquals("p", commands.get(2).args[0]);
        assertArrayEquals(new String[] {"x", "y"}, (String[]) commands.get(2).args[1]);
    }

    @Test
    void aNullResultOfAReferenceTypeIsNull() {
        returning(null);
        assertNull(TaskStubs.stub(Primitives.class).list(List.of()));
    }

    @Test
    void anInterfaceIsStubbed() {
        Remote stub = TaskStubs.stub(Remote.class);
        assertInstanceOf(TaskStubs.Stub.class, stub);
        returning("fetched");
        assertEquals("fetched", stub.fetch("id-1"));
        assertEquals("shape_remote", commands.get(0).name);
        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, stub::label);
        assertTrue(e.getMessage().contains("Remote.label is not a @WorkerTask method"), e.getMessage());
    }

    @Test
    void anAbstractClassIsStubbedWithoutItsConstructor() {
        AbstractTasks stub = TaskStubs.stub(AbstractTasks.class);
        returning(3);
        assertEquals(3, stub.count("k"));
        assertEquals("shape_abstract", commands.get(0).name);
    }

    @Test
    void inheritedProtectedAndPackagePrivateTasksAreScheduled() {
        Typed stub = TaskStubs.stub(Typed.class);
        returning("ok");
        assertEquals("ok", stub.inherited("1"));
        assertEquals("ok", stub.guarded("2"));
        assertEquals("ok", stub.packaged("3"));
        assertEquals(
                List.of("shape_inherited", "shape_guarded", "shape_packaged"),
                commands.stream().map(c -> c.name).toList());
        assertEquals(Base.class, commands.get(0).method.getDeclaringClass());
    }

    @Test
    void anOverrideOfAGenericMethodIsScheduledAlsoThroughTheSuperclass() {
        Typed stub = TaskStubs.stub(Typed.class);
        Order order = new Order("book", 1);
        returning("ok");
        assertEquals("ok", stub.handle(order));
        Base<Order> asBase = stub;
        assertEquals("ok", asBase.handle(order)); // through the bridge method
        assertEquals(List.of("shape_typed", "shape_typed"), commands.stream().map(c -> c.name).toList());
        assertEquals(Typed.class, commands.get(1).method.getDeclaringClass());
        assertArrayEquals(new Class<?>[] {Order.class}, commands.get(1).method.getParameterTypes());
    }

    @Test
    void aMethodThatIsNotATaskFails() {
        Typed stub = TaskStubs.stub(Typed.class);
        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, stub::notATask);
        assertTrue(e.getMessage().contains("Typed.notATask is not a @WorkerTask method"), e.getMessage());
        assertTrue(e.getMessage().contains("a workflow calls only the tasks of Typed"), e.getMessage());
    }

    @Test
    void theStubDeclaresOnlyTheMethodsACallCanReach() throws Exception {
        Typed stub = TaskStubs.stub(Typed.class);
        assertEquals("final methods stay", stub.fixed());
        Class<?> type = stub.getClass();
        assertEquals(
                List.of("echo", "guarded", "handle", "inherited", "notATask", "packaged"),
                Arrays.stream(type.getDeclaredMethods())
                        .filter(m -> !m.isSynthetic()) // the test coverage tool adds one
                        .map(Method::getName)
                        .sorted()
                        .toList());
        // the bridge handle(Object) of Typed stays: it calls handle(Order), which the stub has
        assertArrayEquals(new Class<?>[] {Order.class}, type.getDeclaredMethod("handle", Order.class).getParameterTypes());
        assertTrue(Modifier.isPublic(type.getDeclaredMethod("inherited", String.class).getModifiers()));
        assertTrue(Modifier.isProtected(type.getDeclaredMethod("guarded", String.class).getModifiers()));
        assertEquals(0, type.getDeclaredMethod("packaged", String.class).getModifiers());
        assertEquals(0, type.getDeclaredConstructors().length);
        assertTrue(Arrays.stream(type.getDeclaredFields()).allMatch(Field::isSynthetic));
        assertTrue(TaskStubs.stub(Primitives.class)
                .getClass()
                .getDeclaredMethod("varargs", String.class, String[].class)
                .isVarArgs());
    }

    @Test
    void aGenericMethodReturnsItsValueAsTheTypeOfTheSubclass() {
        Typed stub = TaskStubs.stub(Typed.class);
        Order order = new Order("book", 1);
        returning(order);
        Order out = stub.echo(order);
        assertSame(order, out);
        assertEquals("shape_echo", commands.get(0).name);
    }

    @Test
    void aPublicMethodInheritedFromAClassThatIsNotPublicIsScheduled() throws Exception {
        assertTrue(
                Exposed.class.getDeclaredMethod("bridged", String.class).isBridge(),
                "the compiler adds a bridge that calls the superclass");
        Exposed stub = TaskStubs.stub(Exposed.class);
        returning("ok");
        assertEquals("ok", stub.bridged("1"));
        assertEquals("ok", stub.bridged((CharSequence) "2"));
        NotPublicBase asBase = stub;
        assertEquals("ok", asBase.bridged("3"));
        assertEquals(
                List.of("shape_bridged", "shape_overload", "shape_bridged"),
                commands.stream().map(c -> c.name).toList());
        assertEquals(List.of("id"), List.copyOf(commands.get(0).input.keySet()));
    }

    @Test
    void aPublicMethodInheritedThroughSeveralClassesThatAreNotPublicIsScheduled() {
        ExposedLeaf leaf = TaskStubs.stub(ExposedLeaf.class);
        returning("ok");
        assertEquals("ok", leaf.bridged("1"));
        assertEquals("shape_bridged", commands.get(0).name);

        ExposedTyped typed = TaskStubs.stub(ExposedTyped.class);
        Order order = new Order("book", 1);
        assertEquals("ok", typed.handle(order));
        Base<Order> asBase = typed;
        assertEquals("ok", asBase.handle(order));
        assertEquals("ok", typed.inherited("2"));
        assertEquals(
                List.of("shape_bridged", "shape_not_public_typed", "shape_not_public_typed", "shape_inherited"),
                commands.stream().map(c -> c.name).toList());
    }

    /** A class loader that defines the task classes of this test and gives no class files for them. */
    private static ClassLoader withoutClassFiles() {
        ClassLoader parent = TaskStubShapesTest.class.getClassLoader();
        String prefix = TaskStubShapesTest.class.getName() + "$";
        return new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith(prefix)) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded != null) {
                        return loaded;
                    }
                    try (InputStream in = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                        byte[] bytes = in.readAllBytes();
                        return defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
            }

            @Override
            public URL getResource(String name) {
                return name.endsWith(".class") ? null : super.getResource(name);
            }

            @Override
            public InputStream getResourceAsStream(String name) {
                return name.endsWith(".class") ? null : super.getResourceAsStream(name);
            }
        };
    }

    @Test
    void aMethodOfTheSuperclassThatImplementsAnInterfaceMethodIsScheduledThroughTheInterface() throws Exception {
        assertTrue(HandlerTasks.class.getDeclaredMethod("handle", Object.class).isBridge());
        HandlerTasks handler = TaskStubs.stub(HandlerTasks.class);
        returning("ok");
        assertEquals("ok", handler.handle("1"));
        Handler<String> asHandler = handler;
        assertEquals("ok", asHandler.handle("2")); // through the bridge, which calls the superclass
        assertEquals(
                List.of("shape_handler_impl", "shape_handler_impl"),
                commands.stream().map(c -> c.name).toList());
        assertEquals(HandlerImpl.class, commands.get(1).method.getDeclaringClass());
        assertArrayEquals(new Object[] {"2"}, commands.get(1).args);

        commands.clear();
        GetterTasks getter = TaskStubs.stub(GetterTasks.class);
        assertEquals("ok", getter.get());
        Getter asGetter = getter;
        assertEquals("ok", asGetter.get());
        assertEquals(
                List.of("shape_getter_impl", "shape_getter_impl"),
                commands.stream().map(c -> c.name).toList());
    }

    @Test
    void withoutClassFilesATaskClassWithNoBridgeMethodIsStubbed() throws Exception {
        Class<?> type = withoutClassFiles().loadClass(FirstUse.class.getName());
        assertNotSame(FirstUse.class, type);
        assertNull(type.getResourceAsStream("TaskStubShapesTest$FirstUse.class"));
        Object stub = TaskStubs.stub(type);
        returning("ok");
        assertEquals("ok", type.getMethod("run", String.class).invoke(stub, "1"));
        assertEquals("shape_first_use", commands.get(0).name);
    }

    @Test
    void withoutClassFilesATaskClassWithABridgeMethodIsRefused() throws Exception {
        Class<?> type = withoutClassFiles().loadClass(ExposedOnly.class.getName());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> TaskStubs.stub(type));
        assertTrue(
                e.getMessage().contains("cannot read the class file of " + ExposedOnly.class.getName()), e.getMessage());
    }

    @Test
    void anInterfaceInheritsTheTasksOfItsSuperInterface() {
        RemoteMore stub = TaskStubs.stub(RemoteMore.class);
        returning("ok");
        assertEquals("ok", stub.more("1"));
        assertEquals("ok", stub.fetch("2"));
        assertEquals(List.of("shape_more", "shape_remote"), commands.stream().map(c -> c.name).toList());
        assertThrows(UnsupportedOperationException.class, stub::label);
    }

    @Test
    void anAbstractClassInheritsTheTasksOfAnInterfaceItDoesNotImplement() {
        Partial stub = TaskStubs.stub(Partial.class);
        returning("ok");
        assertEquals("ok", stub.fetch("1"));
        assertEquals("shape_remote", commands.get(0).name);
    }

    @Test
    void ofTwoInterfacesThatDeclareAMethodTheMoreSpecificOneGivesTheTask() {
        Diamond stub = TaskStubs.stub(Diamond.class);
        returning("ok");
        assertEquals("ok", stub.pick("1"));
        Top asTop = stub;
        assertEquals("ok", asTop.pick("2"));
        assertEquals(List.of("shape_left", "shape_left"), commands.stream().map(c -> c.name).toList());
    }

    @Test
    void ofTwoInterfacesWithNoRelationTheOneWithTheTaskGivesIt() {
        Both stub = TaskStubs.stub(Both.class);
        returning("ok");
        assertEquals("ok", stub.same("1"));
        assertEquals("shape_same", commands.get(0).name);
    }

    @Test
    void anOverrideWithANarrowerReturnTypeIsScheduledAlsoThroughTheSuperclass() {
        Narrow stub = TaskStubs.stub(Narrow.class);
        returning("ok");
        assertEquals("ok", stub.get("1"));
        Wide asWide = stub;
        assertEquals("ok", asWide.get("2")); // through the bridge method
        assertEquals(List.of("shape_narrow", "shape_narrow"), commands.stream().map(c -> c.name).toList());
    }

    @Test
    void aSuperclassInAnotherPackageKeepsItsPackagePrivateMethods() {
        Near stub = TaskStubs.stub(Near.class);
        returning("ok");
        assertEquals("ok", stub.far("1"));
        assertEquals("shape_far", commands.get(0).name);
        assertEquals(Near.class.getPackageName(), stub.getClass().getPackageName());
        // callsUnseen is not a task; unseen is not inherited, so the stub has no method of that name
        assertThrows(UnsupportedOperationException.class, stub::callsUnseen);
        assertFalse(Arrays.stream(stub.getClass().getDeclaredMethods()).anyMatch(m -> m.getName().equals("unseen")));
    }

    @Test
    void aSealedTaskClassCannotBeStubbed() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> TaskStubs.stub(Closed.class));
        assertTrue(e.getMessage().contains("Closed is sealed"), e.getMessage());
        Permitted permitted = TaskStubs.stub(Permitted.class);
        returning("ok");
        assertEquals("ok", permitted.run("1"));
    }

    @Test
    void theFirstUseFromManyThreadsMakesOneStubClass() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Class<?>>> made = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                made.add(pool.submit(() -> {
                    start.await();
                    return TaskStubs.stub(FirstUse.class).getClass();
                }));
            }
            start.countDown();
            Set<Class<?>> classes = new HashSet<>();
            for (Future<Class<?>> f : made) {
                classes.add(f.get(30, TimeUnit.SECONDS));
            }
            assertEquals(1, classes.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void toStringEqualsAndHashCodeStayTheClassesOwn() {
        WithIdentity stub = TaskStubs.stub(WithIdentity.class);
        assertEquals("its own toString", stub.toString());
        assertEquals(42, stub.hashCode());
        assertEquals(stub, new WithIdentity());

        Primitives plain = TaskStubs.stub(Primitives.class);
        assertEquals(plain, plain);
        assertNotEquals(plain, TaskStubs.stub(Primitives.class));
        assertEquals(System.identityHashCode(plain), plain.hashCode());
        assertTrue(plain.toString().contains("$$ConductorStub"), plain.toString());
    }

    @Test
    void aMethodOfAnInterfaceTheClassImplementsIsNotATask() {
        WithIdentity stub = TaskStubs.stub(WithIdentity.class);
        assertThrows(UnsupportedOperationException.class, () -> stub.apply("x"));
        Function<String, String> asFunction = stub;
        assertThrows(UnsupportedOperationException.class, () -> asFunction.apply("x")); // through the bridge method
        assertThrows(UnsupportedOperationException.class, () -> stub.andThen(s -> s)); // a default method
    }

    @Test
    void aPrivateNestedClassIsStubbed() {
        Hidden stub = TaskStubs.stub(Hidden.class);
        returning("ok");
        assertEquals("ok", stub.run("1"));
        assertEquals("shape_hidden", commands.get(0).name);
    }

    @Test
    void theStubIsASubclassInThePackageOfTheTaskClass() {
        Class<?> stub = TaskStubs.stub(Typed.class).getClass();
        assertEquals(Typed.class.getName() + "$$ConductorStub", stub.getName());
        assertTrue(TaskStubs.isStubClass(stub.getName()));
        assertSame(Typed.class, stub.getSuperclass());
        assertSame(Typed.class.getClassLoader(), stub.getClassLoader());
        assertEquals(Typed.class.getPackageName(), stub.getPackageName());
        assertSame(stub, TaskStubs.stub(Typed.class).getClass(), "one stub class per task class");

        Class<?> ofInterface = TaskStubs.stub(Remote.class).getClass();
        assertSame(Object.class, ofInterface.getSuperclass());
        assertTrue(Remote.class.isAssignableFrom(ofInterface));
        assertFalse(Modifier.isAbstract(ofInterface.getModifiers()));
    }
}
