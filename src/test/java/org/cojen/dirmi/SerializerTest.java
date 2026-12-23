/*
 *  Copyright 2022 Cojen.org
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.cojen.dirmi;

import java.io.IOException;

import java.lang.reflect.Constructor;

import java.math.BigDecimal;

import java.net.ServerSocket;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import java.util.concurrent.ConcurrentHashMap;

import org.junit.*;
import static org.junit.Assert.*;

import org.cojen.maker.ClassMaker;
import org.cojen.maker.MethodMaker;

/**
 * 
 *
 * @author Brian S O'Neill
 */
public class SerializerTest {
    public static void main(String[] args) throws Exception {
        org.junit.runner.JUnitCore.main(SerializerTest.class.getName());
    }

    private final List<Environment> mEnvs = new ArrayList<>();

    @After
    public void teardown() throws Exception {
        for (Environment env : mEnvs) {
            env.close();
        }
    }

    @Test
    public void basic() throws Exception {
        var env = newEnvironment(new StringBuilderSerializer(), new ConcurrentHashMapSerializer());

        env.export("main", new R1Server());

        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 r1 = session.root();

        Object obj = r1.echo(new StringBuilder("hello"));
        assertTrue(obj instanceof StringBuilder);
        assertEquals("hello", obj.toString());

        var map = new ConcurrentHashMap<String, String>();
        map.put("hello", "world");

        obj = r1.echo(map);
        assertTrue(obj instanceof ConcurrentHashMap);
        assertEquals("world", ((ConcurrentHashMap) obj).get("hello"));

        var map2 = new HashMap<String, String>();
        map2.put("hello!", "world!");
        obj = r1.echo(map2);
        assertTrue(!(obj instanceof ConcurrentHashMap));
        assertEquals("world!", ((Map) obj).get("hello!"));
    }

    @Test
    public void mismatch() throws Exception {
        var clientEnv = newEnvironment
            (new ConcurrentHashMapSerializer(), new UUIDSerializer(), new OptionalSerializer());

        var serverEnv = newEnvironment(new StringBuilderSerializer(), new UUIDSerializer());

        serverEnv.export("main", new R1Server());

        var ss = new ServerSocket(0);
        serverEnv.acceptAll(ss);

        var session = clientEnv.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 r1 = session.root();

        var map = new ConcurrentHashMap<String, String>();
        map.put("hello", "world");

        // Server doesn't support ConcurrentHashMap, and so null is received.
        Object obj = r1.echo(map);
        assertNull(obj);

        // Client doesn't support StringBuilder, and so null is received.
        obj = r1.invent(StringBuilder.class.getName());
        assertNull(obj);

        // Both sides support UUID.
        UUID uuid = UUID.randomUUID();
        obj = r1.echo(uuid);
        assertEquals(uuid, obj);
    }

    @Test
    public void array() throws Exception {
        var env = newEnvironment(new UUIDSerializer());

        env.export("main", new R1Server());

        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 r1 = session.root();

        UUID[] array = { UUID.randomUUID(), UUID.randomUUID() };

        Object obj = r1.echo(array);
        assertArrayEquals(array, (UUID[]) obj);

        UUID[][] array2 = {
            { UUID.randomUUID(), UUID.randomUUID() },
            { UUID.randomUUID(), UUID.randomUUID() }
        };

        obj = r1.echo(array2);
        assertArrayEquals(array2, (UUID[][]) obj);
    }

    @Test
    public void list() throws Exception {
        var env = newEnvironment(new UUIDSerializer());

        env.export("main", new R1Server());

        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 r1 = session.root();

        List<UUID> list = List.of(UUID.randomUUID(), UUID.randomUUID());

        Object obj = r1.echo(list);
        assertEquals(list, (List) obj);
    }

    @Test
    public void simple() throws Exception {
        var env = newEnvironment
            (Serializer.simple(PointClass.class),
             Serializer.simple(PointRec.class),
             Serializer.simple(SomeClass.class),
             Serializer.simple(Thread.State.class),
             // No public fields, and so it won't serialize anything.
             Serializer.simple(HashMap.class));

        env.export("main", new R1Server());

        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 root = session.root();

        assertEquals(new PointClass(1, 2), root.echo(new PointClass(1, 2)));
        assertEquals(new PointRec(1, 2), root.echo(new PointRec(1, 2)));
        assertEquals(new SomeClass(null, null, "hello"),
                     root.echo(new SomeClass("x", "y", "hello")));

        assertEquals(Thread.State.NEW, root.echo(Thread.State.NEW));
        assertEquals(Thread.State.WAITING, root.echo(Thread.State.WAITING));

        var map = new HashMap<String, String>();
        map.put("hello", "world");
        assertEquals(new HashMap<>(), root.echo(map));
    }

    @Test
    public void simpleWrong() throws Exception {
        record Rec() { }

        try {
            Serializer.simple(Rec.class);
            fail();
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Not public"));
        }

        try {
            Serializer.simple(List.class);
            fail();
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("No public no-arg"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void many() throws Exception {
        var classes = new Class[250];
        var serializers = new Serializer[classes.length];

        var key = new Object();

        for (int i=0; i<classes.length; i++) {
            ClassMaker cm = ClassMaker.begin(null, null, key).public_();
            cm.addField(int.class, String.valueOf((char) ('a' + i))).public_().final_();
            cm.asRecord();
            classes[i] = cm.finish();
            serializers[i] = Serializer.simple(classes[i]);
        }

        var env = newEnvironment(serializers);
        env.export("main", new R1Server());

        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 root = session.root();

        for (int i=0; i<classes.length; i++) {
            Object obj = classes[i].getConstructor(int.class).newInstance(i);
            assertEquals(obj, root.echo(obj));
        }
    }

    @Test
    public void bigEnum() throws Exception {
        final int count = 300;

        var key = new Object();

        ClassMaker cm = ClassMaker.begin(null, null, key).public_().enum_().extend(Enum.class);

        MethodMaker ctor = cm.addConstructor(String.class, int.class).private_();
        ctor.invokeSuperConstructor(ctor.param(0), ctor.param(1));

        MethodMaker clinit = cm.addClinit();

        MethodMaker values = cm.addMethod(cm.arrayType(1), "values").public_().static_();
        var arrayVar = values.new_(cm.arrayType(1), count);

        for (int i=0; i<count; i++) {
            String name = String.valueOf((char) ('a' + i));
            cm.addField(cm, name).public_().static_().final_();
            clinit.field(name).set(clinit.new_(cm, name, i));
            arrayVar.aset(i, values.field(name));
        }

        values.return_(arrayVar);

        var enumClass = cm.finish();

        var env = newEnvironment(Serializer.simple(enumClass));
        env.export("main", new R1Server());

        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 root = session.root();

        for (int i=0; i<count; i++) {
            String name = String.valueOf((char) ('a' + i));
            Object obj = enumClass.getField(name).get(null);
            assertEquals(obj, root.echo(obj));
        }
    }

    @Test
    public void adaptRecord() throws Exception {
        String name = getClass().getName() + "$AdaptRecord";

        Class<?> rec1Class;
        Constructor<?> rec1Ctor;
        {
            var key = new Object();
            ClassMaker cm = ClassMaker.beginExplicit(name, null, key).public_();
            cm.addField(int.class, "a");
            cm.addField(double[].class, "c");
            cm.addField(String.class, "d");
            cm.asRecord();
            rec1Class = cm.finish();

            rec1Ctor = rec1Class.getConstructor(int.class, double[].class, String.class);
        }

        Class<?> rec2Class;
        {
            var key = new Object();
            ClassMaker cm = ClassMaker.beginExplicit(name, null, key).public_();
            cm.addField(String[].class, "c");
            cm.addField(String.class, "b");
            cm.addField(int.class, "a");
            cm.asRecord();
            rec2Class = cm.finish();
        }

        var clientEnv = newEnvironment(Serializer.simple(rec1Class));

        var serverEnv = newEnvironment(Serializer.simple(rec2Class));
        serverEnv.export("main", new R1Server());

        var ss = new ServerSocket(0);
        serverEnv.acceptAll(ss);

        var session = clientEnv.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 root = session.root();

        Object rec1 = rec1Ctor.newInstance(123, new double[] {3.14}, "hello");

        Object result = root.echo(rec1);

        assertEquals(123, rec1Class.getMethod("a").invoke(result));
        assertNull(rec1Class.getMethod("c").invoke(result));
        assertNull(rec1Class.getMethod("d").invoke(result));
    }

    @Test
    public void adaptClass() throws Exception {
        String name = getClass().getName() + "$AdaptClass";

        Class<?> rec1Class;
        {
            var key = new Object();
            ClassMaker cm = ClassMaker.beginExplicit(name, null, key).public_();
            cm.addField(int.class, "a").public_();
            cm.addField(double[].class, "c").public_();
            cm.addField(String.class, "d").public_();
            cm.addConstructor().public_();
            rec1Class = cm.finish();
        }

        Class<?> rec2Class;
        {
            var key = new Object();
            ClassMaker cm = ClassMaker.beginExplicit(name, null, key).public_();
            cm.addField(String[].class, "c").public_();
            cm.addField(String.class, "b").public_();
            cm.addField(int.class, "a").public_();
            cm.addConstructor().public_();
            rec2Class = cm.finish();
        }

        var clientEnv = newEnvironment(Serializer.simple(rec1Class));

        var serverEnv = newEnvironment(Serializer.simple(rec2Class));
        serverEnv.export("main", new R1Server());

        var ss = new ServerSocket(0);
        serverEnv.acceptAll(ss);

        var session = clientEnv.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 root = session.root();

        Object rec1 = rec1Class.getConstructor().newInstance();

        rec1Class.getField("a").set(rec1, 123);
        rec1Class.getField("c").set(rec1, new double[] {3.14});
        rec1Class.getField("d").set(rec1, "hello");

        Object result = root.echo(rec1);

        assertEquals(123, rec1Class.getField("a").get(result));
        assertNull(rec1Class.getField("c").get(result));
        assertNull(rec1Class.getField("d").get(result));
    }

    @Test
    public void adaptEnum() throws Exception {
        String name = getClass().getName() + "$AdaptEnum";

        Class<?> enum1Class;
        {
            var key = new Object();
            ClassMaker cm = ClassMaker.beginExplicit(name, null, key).public_().enum_();
            cm.extend(Enum.class);

            cm.addField(cm, "A").public_().static_().final_();
            cm.addField(cm, "B").public_().static_().final_();
            cm.addField(cm, "D").public_().static_().final_();

            MethodMaker mm = cm.addConstructor(String.class, int.class).private_();
            mm.invokeSuperConstructor(mm.param(0), mm.param(1));

            mm = cm.addClinit();
            mm.field("A").set(mm.new_(cm, "A", 2));
            mm.field("B").set(mm.new_(cm, "B", 1));
            mm.field("D").set(mm.new_(cm, "D", 0));
            
            mm = cm.addMethod(cm.arrayType(1), "values").public_().static_();
            var arrayVar = mm.new_(cm.arrayType(1), 3);
            arrayVar.aset(0, mm.field("D"));
            arrayVar.aset(1, mm.field("B"));
            arrayVar.aset(2, mm.field("A"));
            mm.return_(arrayVar);

            enum1Class = cm.finish();
        }

        Class<?> enum2Class;
        {
            var key = new Object();
            ClassMaker cm = ClassMaker.beginExplicit(name, null, key).public_().enum_();
            cm.extend(Enum.class);

            cm.addField(cm, "B").public_().static_().final_();
            cm.addField(cm, "C").public_().static_().final_();

            MethodMaker mm = cm.addConstructor(String.class, int.class).private_();
            mm.invokeSuperConstructor(mm.param(0), mm.param(1));

            mm = cm.addClinit();
            mm.field("B").set(mm.new_(cm, "B", 0));
            mm.field("C").set(mm.new_(cm, "C", 1));

            mm = cm.addMethod(cm.arrayType(1), "values").public_().static_();
            var arrayVar = mm.new_(cm.arrayType(1), 2);
            arrayVar.aset(0, mm.field("B"));
            arrayVar.aset(1, mm.field("C"));
            mm.return_(arrayVar);

            enum2Class = cm.finish();
        }

        var clientEnv = newEnvironment(Serializer.simple(enum1Class));

        var serverEnv = newEnvironment(Serializer.simple(enum2Class));
        serverEnv.export("main", new R1Server());

        var ss = new ServerSocket(0);
        serverEnv.acceptAll(ss);

        var session = clientEnv.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 root = session.root();

        Object A1 = enum1Class.getField("A").get(null);
        Object B1 = enum1Class.getField("B").get(null);
        Object D1 = enum1Class.getField("D").get(null);

        assertNull(root.echo(A1));
        assertEquals(B1, root.echo(B1));
        assertNull(root.echo(D1));
    }

    @Test
    public void serializersOnServerOnly() throws Exception {
        R2 root = connect(serve(new IntRecSerializer()));
        assertEquals("hello", root.echo("hello"));
    }

    @Test
    public void serializersOnClientOnly() throws Exception {
        R2 root = connect(serve(), new IntRecSerializer());
        assertEquals("hello", root.echo("hello"));
        // A type which the remote side doesn't support is transferred as null.
        assertNull(root.echo(new IntRec(5)));
    }

    @Test
    public void serializersInDifferentOrder() throws Exception {
        // Each side has its own serializer instances, as when they're in separate processes.
        // Shared instances would hide the problem because of the TypeCodeMap cache.

        int port = serve(new NameRecSerializer(), new IntRecSerializer());
        R2 root = connect(port, new IntRecSerializer(), new NameRecSerializer());
        assertEquals(new IntRec(5), root.echo(new IntRec(5)));
        assertEquals(new NameRec("bob"), root.echo(new NameRec("bob")));
    }

    @Test
    public void typeCodeCacheRespectsOrder() throws Exception {
        // Two environments in one JVM share serializer instances, but register them in a
        // different order. The second must not use the type codes of the first.

        var s1 = new IntRecSerializer();
        var s2 = new NameRecSerializer();

        R2 first = connect(serve(s1, s2), new IntRecSerializer(), new NameRecSerializer());
        assertEquals(new IntRec(1), first.echo(new IntRec(1)));

        R2 second = connect(serve(s2, s1), new NameRecSerializer(), new IntRecSerializer());
        assertEquals(new IntRec(2), second.echo(new IntRec(2)));
        assertEquals(new NameRec("amy"), second.echo(new NameRec("amy")));
    }

    @Test
    public void referencesPlain() throws Exception {
        checkReferences(123);
    }

    @Test
    public void referencesAfterBoolean() throws Exception {
        checkReferences(true);
    }

    @Test
    public void referencesAfterBigDecimal() throws Exception {
        checkReferences(new BigDecimal("12.34"));
    }

    @Test
    public void referencesAfterRemoteObject() throws Exception {
        checkReferences(new R3() {});
    }

    @Test
    public void referencesAfterCustomValue() throws Exception {
        checkReferences(new IntRec(7), new IntRecSerializer());
    }

    @Test
    public void repeatedCustomValue() throws Exception {
        R2 root = connect(serve(new IntRecSerializer()), new IntRecSerializer());
        var rec = new IntRec(1);

        Pipe pipe = root.roundTrip(null);
        pipe.enableReferences();
        pipe.writeObject(List.of(rec, rec));
        pipe.disableReferences();
        pipe.flush();

        assertEquals(List.of(rec, rec), pipe.readObject());
        assertTrue("server didn't receive one shared instance", pipe.readBoolean());
        pipe.close();
    }

    @Test
    public void repeatedBigDecimal() throws Exception {
        R2 root = connect(serve());
        var value = new BigDecimal("12.34");
        List<Object> list = List.of(value, value);

        Pipe pipe = root.roundTrip(null);
        pipe.enableReferences();
        pipe.writeObject(list);
        pipe.disableReferences();
        pipe.flush();

        assertEquals(list, pipe.readObject());
        pipe.close();
    }

    @Test
    public void repeatedUnsupportedValue() throws Exception {
        // The server doesn't support the IntRec type, so it receives null for each instance.
        var rec = new IntRec(1);
        Object result = roundTripWithReferences
            (List.of(rec, rec, "end"), new NameRecSerializer(), new IntRecSerializer());
        assertEquals(java.util.Arrays.asList(null, null, "end"), result);
    }

    @Test
    public void repeatedValueReadAsNull() throws Exception {
        // A user serializer is permitted to read a value as null.
        var rec = new IntRec(-1);
        Object result = roundTripWithReferences
            (List.of(rec, rec, "end"), new IntRecSerializer(), new IntRecSerializer());
        assertEquals(java.util.Arrays.asList(null, null, "end"), result);
    }

    @Test
    public void leadingUnsupportedValue() throws Exception {
        // An unsupported value is the first one written in reference mode.
        R2 root = connect(serve(new NameRecSerializer()), new IntRecSerializer());
        String str = "x";

        Pipe pipe = root.roundTrip(null);
        pipe.enableReferences();
        pipe.writeObject(new IntRec(1));
        pipe.writeObject(List.of(str, str));
        pipe.disableReferences();
        pipe.flush();

        assertNull(pipe.readObject());
        assertEquals(List.of(str, str), pipe.readObject());
        pipe.close();
    }

    private Object roundTripWithReferences(Object value, Serializer server, Serializer client)
        throws Exception
    {
        R2 root = connect(serve(server), client);

        Pipe pipe = root.roundTrip(null);
        pipe.enableReferences();
        pipe.writeObject(value);
        pipe.disableReferences();
        pipe.flush();

        Object result = pipe.readObject();
        pipe.close();
        return result;
    }

    /**
     * Sends a list containing the given value followed by the same String instance twice,
     * so that the second occurrence is encoded as a back-reference.
     */
    private void checkReferences(Object value, Serializer... serializers) throws Exception {
        var clientSerializers = serializers.length == 0
            ? serializers : new Serializer[] {new IntRecSerializer()};
        R2 root = connect(serve(serializers), clientSerializers);

        String str = "x";
        List<Object> list = List.of(value, str, str);

        Pipe pipe = root.roundTrip(null);
        pipe.enableReferences();
        pipe.writeObject(list);
        pipe.disableReferences();
        pipe.flush();

        assertEquals(list, pipe.readObject());
        pipe.close();
    }

    private int serve(Serializer... serializers) throws Exception {
        Environment env = newEnvironment(serializers);
        env.export("main", new R2Server());
        var ss = new ServerSocket(0);
        env.acceptAll(ss);
        return ss.getLocalPort();
    }

    private R2 connect(int port, Serializer... serializers) throws Exception {
        Environment env = newEnvironment(serializers);
        return env.connect(R2.class, "main", "localhost", port).root();
    }

    private Environment newEnvironment(Serializer... serializers) {
        Environment env = Environment.create();
        mEnvs.add(env);
        env.customSerializers(serializers);
        return env;
    }

    public static class PointClass {
        public int x, y;

        public PointClass() {
        }

        PointClass(int x, int y) {
            this.x = x;
            this.y = y;
        }

        @Override
        public boolean equals(Object obj) {
            var other = (PointClass) obj;
            return x == other.x && y == other.y;
        }
    }

    public record PointRec(int x, int y) {}

    public static class SomeClass {
        public SomeClass() {
            this.e = "e";
        }

        SomeClass(String b, String c, String d) {
            this.b = b;
            this.c = c;
            this.d = d;
            this.e = "e";
        }

        public static String a;
        public transient String b;
        String c;
        public String d;
        public final String e;

        @Override
        public boolean equals(Object obj) {
            var other = (SomeClass) obj;
            return Objects.equals(b, other.b)
                && Objects.equals(c, other.c)
                && Objects.equals(d, other.d)
                && Objects.equals(e, other.e);
        }

        @Override
        public String toString() {
            return "b=" + b + ", c=" + c + ", d=" + d + ", e=" + e;
        }
    }

    public static interface R1 extends Remote {
        Object echo(Object v) throws RemoteException;

        Object invent(String type) throws RemoteException;
    }

    private static class R1Server implements R1 {
        @Override
        public Object echo(Object v) {
            return v;
        }

        @Override
        public Object invent(String type) {
            if (type.equals(StringBuilder.class.getName())) {
                return new StringBuilder("hello!!!");
            }
            throw new IllegalArgumentException();
        }
    }

    public interface R2 extends Remote {
        Object echo(Object obj) throws RemoteException;

        Pipe roundTrip(Pipe pipe) throws IOException;
    }

    private static class R2Server implements R2 {
        @Override
        public Object echo(Object obj) {
            return obj;
        }

        @Override
        public Pipe roundTrip(Pipe pipe) throws IOException {
            Object result;
            try {
                result = pipe.readObject();
                if (result == null) {
                    // Also read and echo the object which follows.
                    Object next = pipe.readObject();
                    pipe.writeObject(result);
                    result = next;
                }
            } catch (IOException e) {
                result = "Server failed to decode: " + e;
            }
            pipe.writeObject(result);
            // Also report whether the first two list elements are the same instance.
            pipe.writeBoolean(result instanceof List<?> list && list.size() > 1
                              && list.get(0) == list.get(1));
            pipe.flush();
            return null;
        }
    }

    public static interface R3 extends Remote {}

    public record IntRec(int x) {}

    public record NameRec(String value) {}

    private static class ConcurrentHashMapSerializer implements Serializer {
        @Override
        public Set<Class<?>> supportedTypes() {
            return Set.of(ConcurrentHashMap.class);
        }

        @Override
        public void write(Pipe pipe, Object obj) throws IOException {
            var map = (ConcurrentHashMap<?,?>) obj;
            pipe.writeInt(map.size());
            for (Map.Entry e : map.entrySet()) {
                pipe.writeObject(e.getKey());
                pipe.writeObject(e.getValue());
            }
        }

        @Override
        public Object read(Pipe pipe) throws IOException {
            int size = pipe.readInt();
            var map = new ConcurrentHashMap<>();
            for (int i=0; i<size; i++) {
                map.put(pipe.readObject(), pipe.readObject());
            }
            return map;
        }
    }

    private static class StringBuilderSerializer implements Serializer {
        @Override
        public Set<Class<?>> supportedTypes() {
            return Set.of(StringBuilder.class);
        }

        @Override
        public void write(Pipe pipe, Object obj) throws IOException {
            pipe.writeObject(((StringBuilder) obj).toString());
        }

        @Override
        public Object read(Pipe pipe) throws IOException {
            return new StringBuilder((String) pipe.readObject());
        }
    }

    private static class UUIDSerializer implements Serializer {
        @Override
        public Set<Class<?>> supportedTypes() {
            return Set.of(UUID.class);
        }

        @Override
        public void write(Pipe pipe, Object obj) throws IOException {
            var uuid = (UUID) obj;
            pipe.writeLong(uuid.getMostSignificantBits());
            pipe.writeLong(uuid.getLeastSignificantBits());
        }

        @Override
        public Object read(Pipe pipe) throws IOException {
            return new UUID(pipe.readLong(), pipe.readLong());
        }
    }

    private static class OptionalSerializer implements Serializer {
        @Override
        public Set<Class<?>> supportedTypes() {
            return Set.of(Optional.class);
        }

        @Override
        public void write(Pipe pipe, Object obj) throws IOException {
            pipe.writeObject(((Optional<?>) obj).orElse(null));
        }

        @Override
        public Object read(Pipe pipe) throws IOException {
            return Optional.ofNullable(pipe.readObject());
        }
    }

    private static class IntRecSerializer implements Serializer {
        @Override
        public Set<Class<?>> supportedTypes() {
            return Set.of(IntRec.class);
        }

        @Override
        public void write(Pipe pipe, Object obj) throws IOException {
            pipe.writeInt(((IntRec) obj).x());
        }

        @Override
        public Object read(Pipe pipe) throws IOException {
            int x = pipe.readInt();
            // Negative values are discarded.
            return x < 0 ? null : new IntRec(x);
        }
    }

    private static class NameRecSerializer implements Serializer {
        @Override
        public Set<Class<?>> supportedTypes() {
            return Set.of(NameRec.class);
        }

        @Override
        public void write(Pipe pipe, Object obj) throws IOException {
            pipe.writeObject(((NameRec) obj).value());
        }

        @Override
        public Object read(Pipe pipe) throws IOException {
            return new NameRec((String) pipe.readObject());
        }
    }
}
