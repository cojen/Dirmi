/*
 *  Copyright 2026 Cojen.org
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

import java.util.Set;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.*;
import static org.junit.Assert.*;

/**
 * 
 *
 * @author Brian S. O'Neill
 */
public class ReconnectTest {
    public static void main(String[] args) throws Exception {
        org.junit.runner.JUnitCore.main(ReconnectTest.class.getName());
    }

    @Test
    public void reconnectUsesNewTypeCodeMap() throws Exception {
        var ss = new ServerSocket(0);
        int localPort = ss.getLocalPort();

        Environment serverEnv = Environment.create();
        serverEnv.export("main", new EchoServer());
        serverEnv.acceptAll(ss);

        Environment clientEnv = Environment.create();
        clientEnv.customSerializers(new PointSerializer());
        Session<Echo> client = clientEnv.connect(Echo.class, "main", "localhost", localPort);

        // RECONNECTED is reported just before the session is usable, so wait for the
        // CONNECTED state which follows it.
        var reconnected = new CountDownLatch(1);
        var seen = new AtomicBoolean();
        client.addStateListener((s, e) -> {
            if (s.state() == Session.State.RECONNECTED) {
                seen.set(true);
            } else if (s.state() == Session.State.CONNECTED && seen.get()) {
                reconnected.countDown();
                return false;
            }
            return true;
        });
 
        // Only affects new connections, so the type code map changes when reconnecting.
        serverEnv.customSerializers(new PointSerializer());
        client.reconnect();

        assertTrue(reconnected.await(30, TimeUnit.SECONDS));
 
        assertEquals("Point[x=1]", client.root().echoString(new Point(1)));

        clientEnv.close();
        serverEnv.close();
    }

    public record Point(int x) {}

    static class PointSerializer implements Serializer {
        @Override
        public Set<Class<?>> supportedTypes() {
            return Set.of(Point.class);
        }

        @Override
        public void write(Pipe pipe, Object obj) throws IOException {
            pipe.writeInt(((Point) obj).x());
        }

        @Override
        public Object read(Pipe pipe) throws IOException {
            return new Point(pipe.readInt());
        }
    }

    public interface Echo extends Remote {
        String echoString(Object obj) throws RemoteException;
    }

    private static class EchoServer implements Echo {
        @Override
        public String echoString(Object obj) {
            return String.valueOf(obj);
        }
    }
}
