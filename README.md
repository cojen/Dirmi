[![Maven Central](https://img.shields.io/maven-central/v/org.cojen/cojen-dirmi.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/org.cojen/cojen-dirmi)

Dirmi is a high-performance, bidirectional remote-object framework for Java, and a replacement for Java RMI. Unlike conventional RPC frameworks that primarily expose services and methods, Dirmi allows applications to exchange live remote objects, making callbacks and distributed object graphs natural.

Dirmi also simplifies interface evolution. Method identifiers are assigned automatically, and Dirmi adapts to differences between client and server interfaces. There's no need to assign and maintain method ordinals, and the two sides don't need identical interface definitions. Compatible methods remain usable even when interfaces evolve independently.

* [Automatic reconnection](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Environment.html#reconnectDelayMillis(int)): Detects when a client-side session loses communication with its peer and automatically attempts to re-establish the connection.
* [Restorable remote objects](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Restorable.html): Automatically restores eligible remote object references after reconnection by re-invoking the methods that originally created them.
* [Customizable remote exceptions](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/RemoteFailure.html): Specify which exception type is used to report remote call failures, including application-specific exception types.
* [Callbacks](https://github.com/cojen/Dirmi/wiki/Remote-callback): Pass remote objects as method arguments, allowing either side to invoke methods on the other.
* [Bidirectional streams](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Pipe.html): Exchange raw bytes and serialized values over a bidirectional pipe abstraction.
* [Batched methods](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Batched.html): Group multiple remote method calls to reduce transport overhead while preserving their execution order.
* [Disposable remote objects](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Disposer.html): Explicitly release remote objects and their associated resources, with optional automatic disposal when client-side references are garbage-collected.
* [Closeable sessions](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Session.html): Manage connection lifetimes explicitly, closing all connections and invalidating associated remote objects when a session is closed.

Dirmi is designed for high performance, and it exceeds the performance of Java RMI. Unlike RMI, Dirmi does not have any firewall restrictions. Only one port needs to be opened for accepting sockets, and both client and server can export remote objects through it.

- [Javadocs](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/package-summary.html)

Like RMI, Dirmi supports [distributed garbage collection](https://en.wikipedia.org/wiki/Distributed_garbage_collection), but only when using the [`AutoDispose`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/AutoDispose.html) annotation. When not used, remote objects must be explicitly [disposed](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Disposer.html) to release memory on both the client and the server. With or without the annotation, remote objects are automatically disposed when sessions are closed, or when the connection is lost.

### Sample

Dirmi is superficially similar to Java RMI in that it requires interfaces to define remote objects. Like RMI, the interface must extend [`Remote`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Remote.html), and each method must declare throwing [`RemoteException`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/RemoteException.html) or a superclass. Dirmi allows alternate exceptions to be declared, using the [`RemoteFailure`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/RemoteFailure.html) annotation.

Here's a simple example interface, which is defined exactly the same as for RMI:

```java
import org.cojen.dirmi.Remote;
import org.cojen.dirmi.RemoteException;

public interface HelloDirmi extends Remote {
    void greetings(String name) throws RemoteException;
}
```

Everything else looks different from RMI. The server implementation of the interface looks like so:

```java
import java.net.ServerSocket;

import org.cojen.dirmi.Environment;

public class HelloDirmiServer implements HelloDirmi {
    public static void main(String[] args) throws Exception {
        Environment env = Environment.create();
        env.export("main", new HelloDirmiServer());
        env.acceptAll(new ServerSocket(1234));
    }

    @Override
    public void greetings(String name) {
        System.out.println("Hello " + name);
    }
}
```

The [`Environment`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Environment.html) is a sharable object containing open sessions and pooled threads for executing them. The example is accepting any session on port 1234, and then sending a shared instance of the server to it. Sessions remain open as long as both endpoints are alive and have not explicitly closed it. The client code for establishing the session and receiving the remote object looks like:

```java
import org.cojen.dirmi.Environment;
import org.cojen.dirmi.Session;

public class HelloDirmiClient {
    public static void main(String[] args) throws Exception {
        Environment env = Environment.create();
        String host = args[0];
        int port = 1234;
        Session<HelloDirmi> session = env.connect(HelloDirmi.class, "main", host, port);
        HelloDirmi client = session.root();

        client.greetings("Dirmi");

        env.close();
    }
}
```

Like the server, the client needs an `Environment` for managing sessions. Upon establishing a session, it accesses the root object exported by the server and calls it.

## Remote callbacks

Implementing remote callbacks requires no special effort because of Dirmi's bidirectional design. Simply pass one or more remote objects to a remote method. 

```java
public interface WeatherService extends Remote {
    /**
     * Predict the weather and pass status to the listener.
     */
    void predict(Location loc, int days, PredictionListener listener) throws RemoteException;
}

public interface PredictionListener extends Remote {
    /**
     * Called during prediction to indicate how complete it is.
     * Return false if prediction should cease.
     */
    boolean progress(double amount) throws RemoteException;

    @Disposer
    void predictionComplete(WeatherReport report) throws RemoteException;
}
```

The client side might look like so:

```java
    WeatherService service = ...
 
    class OurListener implements PredictionListener {
        volatile boolean shouldStop;
 
        @Override
        public boolean progress(double amount) {
            System.out.println("Prediction progress: " + amount);
            return !shouldStop;
        }
 
        @Override
        public void predictionComplete(WeatherReport report) {
            System.out.println("Weather report: " + report);
        }
    }
 
    OurListener listener = new OurListener();
    service.predict(loc, 7, listener);
    ...
```

And the server side might be:

```java
    @Override
    public void predict(Location loc, int days, PredictionListener listener) {
        Predictor predictor = startPrediction(loc, days);
        try {
            while (true) {
                double progress = predictor.waitForProgress();
                if (progress >= 1.0) {
                    break;
                }
                if (!listener.progress(progress)) {
                    predictor.stopPrediction();
                    return;
                }
            }
            listener.predictionComplete(predictor.getReport());
        } catch (RemoteException e) {
            predictor.stopPrediction();
        } finally {
            Session.dispose(listener);
        }
    }
```

## Testing with Dirmi

For writing tests which use Dirmi, the easiest thing to do is to create an [`Environment`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Environment.html) which uses a local [`Connector`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Connector.html#local(org.cojen.dirmi.Environment)):

```java
    Environment env = Environment.create();
    env.connector(Connector.local(env));
```

The `Environment` instance is now is acting as both the client and the server.

```java
    // Export the root server-side object.
    env.export("main", new TestObjServer());

    // Access the client-side session and the root remote object.
    Session<TestObj> session = env.connect(TestObj.class, "main", null);
    TestObj test = session.root();
```

Testing in this fashion doesn't use true network sockets, but instead uses process-local pipes. To test with actual sockets without worrying about port collisions, create a `ServerSocket` which automatically selects an available port:

```java
    // Passing 0 indicates that the port number should be automatically selected.
    ServerSocket ss = new ServerSocket(0);
    int localPort = ss.getLocalPort();

    Environment serverEnv = Environment.create();
    serverEnv.export("main", new TestObjServer());
    serverEnv.acceptAll(ss);

    Environment clientEnv = Environment.create();
    // Connect with the local port which was automatically selected.
    Session<TestObj> session = clientEnv.connect(TestObj.class, "main", "localhost", localPort);
    TestObj test = session.root();
```

Be sure to close both environments when the test finishes to ensure that all sockets are closed.

### Connection failure testing

A background [ping](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Environment.html#pingTimeoutMillis(int)) task detects when a session can no longer communicate with its remote peer, and it initiates a reconnect sequence when this happens. In the meantime, all operations against existing remote objects will throw a remote exception. Objects which are [`Restorable`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Restorable.html) (including the root object) should automatically work again when the reconnect completes. To test this behavior, an explicit [`reconnect`](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Session.html#reconnect()) can be initiated at any time.

```java
    Session<?> session = Session.access(obj);
    session.reconnect();
```

To control how responsive the reconnect is, adjust the [reconnect delay](https://cojen.github.io/Dirmi/javadoc/org.cojen.dirmi/org/cojen/dirmi/Environment.html#reconnectDelayMillis(int)). To have any effect, this setting must be made against the environment before connecting the session.
