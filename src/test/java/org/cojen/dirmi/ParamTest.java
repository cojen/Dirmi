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

import java.net.ServerSocket;

import java.util.TreeSet;

import org.junit.*;
import static org.junit.Assert.*;

/**
 * 
 *
 * @author Brian S O'Neill
 */
public class ParamTest {
    public static void main(String[] args) throws Exception {
        org.junit.runner.JUnitCore.main(ParamTest.class.getName());
    }

    @Test
    public void echo() throws Exception {
        var env = Environment.create();
        env.export("main", new R1Server());
        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R1.class, "main", "localhost", ss.getLocalPort());
        R1 r1 = session.root();

        assertTrue(r1.echo(true));
        assertFalse(r1.echo(false));
        assertEquals('a', r1.echo('a'));
        assertTrue(1.23f == r1.echo(1.23f));
        assertTrue(2.34d == r1.echo(2.34d));
        assertEquals(-1, r1.echo((byte) -1));
        assertEquals(12345, r1.echo((short) 12345));
        assertEquals(Integer.MAX_VALUE, r1.echo(Integer.MAX_VALUE));
        assertEquals(Long.MIN_VALUE, r1.echo(Long.MIN_VALUE));
        assertEquals("hello", r1.echo("hello"));
        assertEquals(null, r1.echo((Object) null));

        var result = (Object[]) r1.echo(new R1[] {r1});
        assertEquals(1, result.length);
        assertEquals(r1, result[0]);

        env.close();
    }

    @RemoteFailure(declared=false)
    public static interface R1 extends Remote {
        boolean echo(boolean v);

        char echo(char v);

        float echo(float v);

        double echo(double v);

        byte echo(byte v);

        short echo(short v);

        int echo(int v);

        long echo(long v);

        Object echo(Object v);
    }

    private static class R1Server implements R1 {
        @Override
        public boolean echo(boolean v) {
            return v;
        }

        @Override
        public char echo(char v) {
            return v;
        }

        @Override
        public float echo(float v) {
            return v;
        }

        @Override
        public double echo(double v) {
            return v;
        }

        @Override
        public byte echo(byte v) {
            return v;
        }

        @Override
        public short echo(short v) {
            return v;
        }

        @Override
        public int echo(int v) {
            return v;
        }

        @Override
        public long echo(long v) {
            return v;
        }

        @Override
        public Object echo(Object v) {
            return v;
        }
    }

    @Test
    public void remoteArrayParameter() throws Exception {
        var env = Environment.create();
        env.export("main", new CounterServer());
        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(Counter.class, "main", "localhost", ss.getLocalPort());
        Counter root = session.root();

        assertEquals(2, root.count(new ItemServer[2]));
        assertEquals(6, root.count(new ItemServer[2][3]));
        assertEquals(30, root.count(new ItemServer[2][3][5]));

        var item = new ItemServer();
        assertEquals(item, root.echo(new ItemServer[] {item})[0]);

        env.close();
    }

    public interface Item extends Remote {
        void ping() throws RemoteException;
    }

    private static class ItemServer implements Item {
        @Override
        public void ping() {
        }
    }

    public interface Counter extends Remote {
        int count(Item[] items) throws RemoteException;

        int count(Item[][] items) throws RemoteException;

        int count(Item[][][] items) throws RemoteException;

        Item[] echo(Item[] items) throws RemoteException;
    }

    private static class CounterServer implements Counter {
        @Override
        public int count(Item[] items) {
            return items.length;
        }

        @Override
        public int count(Item[][] items) {
            int total = 0;
            for (Item[] i : items) {
                total += i.length;
            }
            return total;
        }

        @Override
        public int count(Item[][][] items) {
            int total = 0;
            for (Item[][] i : items) {
                for (Item[] j : i) {
                    total += j.length;
                }
            }
            return total;
        }

        @Override
        public Item[] echo(Item[] items) throws RemoteException {
            return items;
        }
    }

    @Test
    public void wrongClass() throws Exception {
        var env = Environment.create();
        env.export("main", new R2Server());
        var ss = new ServerSocket(0);
        env.acceptAll(ss);

        var session = env.connect(R2.class, "main", "localhost", ss.getLocalPort());
        R2 r2 = session.root();

        try {
            r2.accept(new TreeSet<>(), "hello");
            fail();
        } catch (ClassCastException e) {
            assertTrue(e.getMessage().contains("LinkedHashSet"));
        }

        try {
            r2.generate("hello");
            fail();
        } catch (ClassCastException e) {
            assertTrue(e.getMessage().contains("LinkedHashSet"));
        }

        env.close();
    }

    public static interface R2 extends Remote {
        boolean accept(TreeSet<?> set, String message) throws RemoteException;

        TreeSet<String> generate(String message) throws RemoteException;
    }

    private static class R2Server implements R2 {
        @Override
        public boolean accept(TreeSet<?> set, String message) throws RemoteException {
            return set != null;
        }

        @Override
        public TreeSet<String> generate(String message) throws RemoteException {
            var set = new TreeSet<String>();
            set.add(message);
            return set;
        }
    }
}
