Changelog
=========

v2.4.8
------
* Fixed failure and interrupt handling when requesting a reverse connection.
* Throw a ClassCastException on the client when an object is serialized as the wrong type.
  * Original behavior: For a broken parameter, the client sees a generic ClosedException, and
    the server reports the ClassCastException as uncaught. For a broken return value, the
    client sees a RemoteException which wraps the ClassCastException. In both cases, the
    connection is closed.
  * New behavior: The client sees a ClassCastException for broken parameters and broken return
    values. If only the return value is broken, the server method will still have invoked. In
    both cases, the connection remains open.
* Report an uncaught ClassCastException when a @Data field object is serialized as the wrong
  type, and assign null to the field. Before, this would cause the entire remote object to be
  unavailable. Either a ClassCastException would be thrown, or a RemoteException wrapping a
  ClassCastException would be thrown.

v2.4.7 (2026-12-24)
------
* Fixed a NullPointerException during session setup when only one side had custom serializers.
* Fixed custom type code mismatches when the client and server register serializers in a
  different order. The fix is on the server side.
* Fixed custom type codes being assigned incorrectly when environments register the same
  serializers in a different order.
* Fixed decoding of references which follow booleans, BigDecimals, remote objects, or custom
  serialized objects. Only applicable when reference tracking is enabled.
* Fixed how custom serialized objects are written when reference tracking is enabled. Before,
  the write never honored the mode. Both sides should be upgraded if a serializer can read
  values as null, or if the remote side doesn't support the type.
* Fixed client-side custom type handling when reconnecting and the server-side has changed.
* Fixed UTF-8 surrogate pair encoding, replacing a workaround introduced in version 2.4.5.
* Fixed serialization of Throwables which refer back to themselves as suppressed.
* Fixed a bug which prevented root remote objects from having data fields.
* Added a method to reconnect a session and wait for the reconnect to finish.
* Support passing typed object arrays to/from remote methods.

v2.4.6 (2026-12-10)
------
* When deserializing an exception, check if the class is actually a Throwable before attempting
  to construct it.
* By default, secure connections use HTTPS for the endpoint identification algorithm. Before,
  no algorithm was set.

v2.4.5 (2026-11-06)
------
* Fixed string encoding/decoding issues which could corrupt the pipe data stream.
* Fixed a bug during reconnect in which a transient failure would stop the reconnect.
* Fixed remote interfaces which have more than 255 methods, when some of them are data methods.
  The wrong remote method was being invoked.
* Fixed a bug which prevented remote methods from being named "invoke" or "batchFinish". This
  is because the generated method signature conflicted with an internal helper method.
* Fixed simple serializers which contain final fields or overrides of inherited fields.
* Fixed how custom type codes are selected, preventing client-server compatibility issues when
  new standard types are defined.
* Perform strict serializer descriptor validation, preventing hangs when the two sides aren't
  using the same kind of serializer.

v2.4.4 (2026-05-24)
------
* Generate server session identifiers using a secure random number generator.
* Custom Executor only needs to implement AutoCloseable instead of Closeable.

v2.4.3 (2025-06-20)
------
* Updated some dependencies.

v2.4.2 (2025-03-01)
------
* Added a pipe method for skipping a fixed amount of bytes, and added a method to skip objects.
* Added support for data methods.
* Fixed a race condition which caused AutoDisposed objects to be disposed of prematurely.
* Fixed disposed stub cleanup by calling the correct method.
* Fixed handling of root stub reconnect when declared as AutoDispose.
* Eagerly attempt to restore stubs after a reconnect.
* Eagerly disable reference mode when writing stubs and skeletons.

v2.4.1 (2024-11-01)
------
* The Pipe interface also implements ByteChannel now.

v2.4.0 (2024-10-10)
------
* Ignore static methods in remote interfaces.
* Added pipe methods for efficiently encoding and decoding complex objects.
* Added support for automatic remote object disposal.
* Added a session reconnect method.
* Optimize reading and writing primitive arrays.

v2.3.3 (2024-04-10)
------
* Fixed a bug when comparing the client and server remote interfaces. Remote methods which
  differed only by their annotations or exceptions would sometimes be treated as equal, leading
  to mismatched code generation on the client and server sides.

v2.3.2 (2023-07-30)
------
* More lenient restorable object race condition fixes.

v2.3.1 (2023-06-28)
------
* Fixed a race condition which prevented lenient restorable objects from being restored.

v2.3.0 (2023-03-04)
------
* Fixed a bug when a restored object has access to a method which wasn't originally implemented.
* Fixed a few race conditions during object restoration.
* Replaced the Session.stateListener method with addStateListener.
* Added a debug option to close pipes when they are recycled.
* Methods unimplemented on the server throw an exception only allowed by the RemoteFailure
  annotation. Before, UnimplementedException would be thrown always.
* RemoteException now includes the remote address.
* Added a lenient option for restorable methods.

v2.2.0 (2023-02-04)
------
* Relax the pipe recycling check to consider the case when the remote side has already sent the
  next request. This prevents a bogus IllegalStateException from being thrown.
* Added a feature to stitch a local stack trace when reading throwables.
* Added a feature to pass an uncaught exception directly to the handler.
* Added a feature to transfer bytes from a pipe to an OutputStream.

v2.1.0 (2023-01-06)
------
* Fixed a bug when reading arrays of length zero when the input stream has no available bytes.
* Fixed handling of remote methods which have custom remote exceptions when restoring sessions.
* Added a feature to observe all accepted sockets.

v2.0.0 (2022-12-09)
------
* Version 2 is a complete rewrite.
