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

package org.cojen.dirmi.core;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

import java.lang.reflect.Array;

import java.io.EOFException;
import java.io.InputStream;
import java.io.InvalidObjectException;
import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.io.OutputStream;
import java.io.StreamCorruptedException;
import java.io.UTFDataFormatException;

import java.math.BigInteger;
import java.math.BigDecimal;

import java.net.SocketAddress;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import java.util.function.Consumer;

import org.cojen.dirmi.ClosedException;
import org.cojen.dirmi.NoSuchObjectException;
import org.cojen.dirmi.Pipe;

import static org.cojen.dirmi.core.TypeCodes.*;

/**
 * 
 *
 * @author Brian S O'Neill
 */
class BufferedPipe implements Pipe {
    private static final int MAX_BUFFER_SIZE = 8192; // must be a power of 2

    static final VarHandle cShortArrayBEHandle;
    static final VarHandle cIntArrayBEHandle;
    static final VarHandle cLongArrayBEHandle;

    static {
        try {
            cShortArrayBEHandle = MethodHandles.byteArrayViewVarHandle
                (short[].class, ByteOrder.BIG_ENDIAN);
            cIntArrayBEHandle = MethodHandles.byteArrayViewVarHandle
                (int[].class, ByteOrder.BIG_ENDIAN);
            cLongArrayBEHandle = MethodHandles.byteArrayViewVarHandle
                (long[].class, ByteOrder.BIG_ENDIAN);
        } catch (Exception e) {
            throw CoreUtils.rethrow(e);
        }
    }

    private final SocketAddress mLocalAddress, mRemoteAddress;

    private final InputStream mSourceIn;
    private final OutputStream mSourceOut;

    private byte[] mInBuffer;
    private int mInPos, mInEnd;

    private ReferenceLookup mInRefLookup;

    protected byte[] mOutBuffer;
    protected int mOutEnd;

    private ReferenceMap mOutRefMap;

    private In mIn;
    private Out mOut;

    private TypeCodeMap mTypeCodeMap;

    BufferedPipe(InputStream in, OutputStream out) {
        this(null, null, in, out);
    }

    BufferedPipe(SocketAddress localAddr, SocketAddress remoteAddr,
                 InputStream in, OutputStream out)
    {
        mLocalAddress = localAddr;
        mRemoteAddress = remoteAddr;
        Objects.requireNonNull(in);
        Objects.requireNonNull(out);
        mSourceIn = in;
        mSourceOut = out;
        // Initial buffer sizes must be a power of 2.
        mInBuffer = new byte[32];
        mOutBuffer = new byte[32];

        initTypeCodeMap(TypeCodeMap.STANDARD);
    }

    final void initTypeCodeMap(TypeCodeMap tcm) {
        mTypeCodeMap = tcm;
        VarHandle.storeStoreFence();
    }

    @Override
    public final int read() throws IOException {
        int pos = mInPos;
        int avail = mInEnd - pos;
        byte[] buf = mInBuffer;

        if (avail <= 0) {
            try {
                avail = doRead(buf, 0, buf.length);
            } catch (IOException e) {
                throw inputException(e);
            }
            if (avail <= 0) {
                return -1;
            }
            pos = 0;
            mInEnd = avail;
            buf = mInBuffer;
        }

        int b = buf[pos++] & 0xff;
        mInPos = pos;
        return b;
    }

    @Override
    public final int read(byte[] b) throws IOException {
        return read(b, 0, b.length);
    }

    @Override
    public final int read(byte[] b, int off, int len) throws IOException {
        int avail = available();
        byte[] buf = mInBuffer;

        if (avail <= 0) {
            try {
                if (len >= buf.length) {
                    // Note: Don't call doRead since it can expand the wrong buffer.
                    int amt = mSourceIn.read(b, off, len);
                    if (amt == len && buf.length < MAX_BUFFER_SIZE) {
                        // Filled the buffer, so try to expand it for the next time.
                        expandInBuffer(buf);
                    }
                    return amt;
                }
                if (len <= 0) {
                    return 0;
                }
                avail = doRead(buf, 0, buf.length);
            } catch (IOException e) {
                throw inputException(e);
            }
            if (avail <= 0) {
                return -1;
            }
            mInPos = 0;
            mInEnd = avail;
            buf = mInBuffer;
        }

        len = Math.min(avail, len);
        System.arraycopy(buf, mInPos, b, off, len);
        mInPos += len;
        return len;
    }

    @Override
    public final long skip(long n) throws IOException {
        if (n <= 0) {
            return 0;
        }

        int avail = available();

        if (avail > 0) {
            if (n >= avail) {
                mInPos = 0;
                mInEnd = 0;
                return avail;
            }
            mInPos += (int) n;
            return n;
        }

        try {
            return mSourceIn.skip(n);
        } catch (IOException e) {
            throw inputException(e);
        }
    }

    @Override
    public final void skipNBytes(long n) throws IOException {
        if (n > 0) {
            int avail = available();

            if (avail > 0) {
                if (n >= avail) {
                    mInPos = 0;
                    mInEnd = 0;
                    if ((n -= avail) <= 0) {
                        return;
                    }
                } else {
                    mInPos += (int) n;
                    return;
                }
            }

            try {
                mSourceIn.skipNBytes(n);
            } catch (EOFException e) {
                throw inputException(noMoreInput());
            } catch (IOException e) {
                throw inputException(e);
            }
        }
    }

    @Override
    public final int available() {
        return mInEnd - mInPos;
    }

    @Override
    public final void readFully(byte[] b) throws IOException {
        readFully(b, 0, b.length);
    }

    @Override
    public final void readFully(byte[] b, int off, int len) throws IOException {
        while (true) {
            int amt = read(b, off, len);
            if (amt <= 0) {
                if (len == 0) {
                    break;
                }
                throw inputException(noMoreInput());
            }
            if ((len -= amt) <= 0) {
                break;
            }
            off += amt;
        }
    }

    @Override
    public final int skipBytes(int n) throws IOException {
        return (int) skip(n);
    }

    @Override
    public final boolean readBoolean() throws IOException {
        return readUnsignedByte() != 0;
    }

    @Override
    public final byte readByte() throws IOException {
        return (byte) readUnsignedByte();
    }

    @Override
    public final int readUnsignedByte() throws IOException {
        int b = read();
        if (b < 0) {
            throw inputException(noMoreInput());
        }
        return b;
    }

    @Override
    public final short readShort() throws IOException {
        requireInput(2);
        int pos = mInPos;
        short value = (short) cShortArrayBEHandle.get(mInBuffer, pos);
        mInPos = pos + 2;
        return value;
    }

    @Override
    public final int readUnsignedShort() throws IOException {
        return readShort() & 0xffff;
    }

    @Override
    public final char readChar() throws IOException {
        return (char) readShort();
    }

    @Override
    public final int readInt() throws IOException {
        requireInput(4);
        int pos = mInPos;
        int value = (int) cIntArrayBEHandle.get(mInBuffer, pos);
        mInPos = pos + 4;
        return value;
    }

    @Override
    public final long readLong() throws IOException {
        requireInput(8);
        int pos = mInPos;
        long value = (long) cLongArrayBEHandle.get(mInBuffer, pos);
        mInPos = pos + 8;
        return value;
    }

    @Override
    public final float readFloat() throws IOException {
        return Float.intBitsToFloat(readInt());
    }

    @Override
    public final double readDouble() throws IOException {
        return Double.longBitsToDouble(readLong());
    }

    @Override
    public final String readLine() throws IOException {
        // This method is unlikely to be called, so don't bother optimizing it.

        var chars = new char[32];
        int cpos = -1;
        int c;

        while ((c = read()) >= 0) {
            if (c == '\n') {
                break;
            } else if (c == '\r') {
                c = read();
                if (c >= 0 && c != '\n') {
                    mInBuffer[--mInPos] = (byte) c; // pushback
                }
                break;
            } else {
                cpos++;
                if (cpos >= chars.length) {
                    chars = Arrays.copyOf(chars, chars.length << 1);
                }
                chars[cpos] = (char) c;
            }
        }

        return cpos < 0 ? null : new String(chars, 0, cpos + 1);
    }

    @Override
    public final String readUTF() throws IOException {
        return readUTF(readUnsignedShort());
    }

    /**
     * @param len number of bytes to read
     */
    private String readUTF(int len) throws IOException {
        if (len <= 0) {
            return "";
        }

        byte[] bytes;
        int bpos;

        if (len <= MAX_BUFFER_SIZE) {
            requireInput(len);
            bytes = mInBuffer;
            bpos = mInPos;
            mInPos = bpos + len;
        } else {
            bytes = new byte[len];
            readFully(bytes);
            bpos = 0;
        }

        int endpos = bpos + len;
        var chars = new char[len];
        int cpos = 0;

        while (bpos < endpos) {
            int c = bytes[bpos] & 0xff;
            if (c > 127) {
                break;
            }
            bpos++;
            chars[cpos++] = (char) c;
        }

        while (bpos < endpos) {
            int c = bytes[bpos] & 0xff;
            switch (c >> 4) {
            case 0: case 1: case 2: case 3: case 4: case 5: case 6: case 7: {
                bpos++;
                chars[cpos++] = (char) c;
                break;
            }
            case 12: case 13: {
                bpos += 2;
                if (bpos > endpos) {
                    throw inputException(new UTFDataFormatException());
                }
                int c2 = bytes[bpos - 1];
                if ((c2 & 0xc0) != 0x80) {
                    throw inputException(new UTFDataFormatException());
                }
                chars[cpos++] = (char) (((c & 0x1f) << 6) | (c2 & 0x3f));
                break;
            }
            case 14: {
                bpos += 3;
                if (bpos > endpos) {
                    throw inputException(new UTFDataFormatException());
                }
                int c2 = bytes[bpos - 2];
                int c3 = bytes[bpos - 1];
                if ((c2 & 0xc0) != 0x80 || (c3 & 0xc0) != 0x80) {
                    throw inputException(new UTFDataFormatException());
                }
                chars[cpos++] = (char) (((c & 0x0f) << 12) | ((c2 & 0x3f) << 6) | (c3 & 0x3f));
                break;
            }
            case 15: {
                bpos += 4;
                if (bpos > endpos) {
                    throw inputException(new UTFDataFormatException());
                }
                int c2 = bytes[bpos - 3];
                int c3 = bytes[bpos - 2];
                int c4 = bytes[bpos - 1];
                if ((c2 & 0xc0) != 0x80 || (c3 & 0xc0) != 0x80 || (c4 & 0xc0) != 0x80) {
                    throw inputException(new UTFDataFormatException());
                }
                int cp = ((c & 0x07) << 18) | ((c2 & 0x3f) << 12)
                    | ((c3 & 0x3f) << 6) | (c4 & 0x3f);
                if (cp >= 0x10000) {
                    // Split into surrogate pair.
                    cp -= 0x10000;
                    chars[cpos++] = (char) (0xd800 | ((cp >> 10) & 0x3ff));
                    chars[cpos++] = (char) (0xdc00 | (cp & 0x3ff));
                } else {
                    chars[cpos++] = (char) cp;
                }
                break;
            }
            default:
                throw inputException(new UTFDataFormatException());
            }
        }

        return new String(chars, 0, cpos);
    }

    @Override
    public final Object readObject() throws IOException {
        return readObject(null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public final Object readObject(Class type) throws IOException {
        // Simple objects cannot reference themselves. Cases which return directly are for
        // values which the writer doesn't assign reference identifiers to, or they are stashed
        // specially.
        Object simple;

        loop: while (true) {
            int typeCode = readUnsignedByte();
            switch (typeCode) {
            case T_REF_MODE_ON:     mInRefLookup = new ReferenceLookup(); continue;
            case T_REF_MODE_OFF:    mInRefLookup = null; continue;
            case T_REFERENCE:       return readReference(readUnsignedByte());
            case T_REFERENCE_L:     return readReference(readInt());

            case T_REMOTE:          return serverFor(readLong());
            case T_REMOTE_T:        return stubFor(readLong(), readLong());
            case T_REMOTE_TI: {
                long id = readLong();
                long typeId = readLong();
                RemoteInfo info = RemoteInfo.readFrom(this);
                return stubFor(id, typeId, info);
            }

            case T_NULL:            return null;
            case T_VOID:            return Void.TYPE;
            case T_OBJECT:          simple = new Object(); break loop;
            case T_TRUE:            return Boolean.TRUE;
            case T_FALSE:           return Boolean.FALSE;
            case T_CHAR:            simple = readChar(); break loop;
            case T_FLOAT:           simple = readFloat(); break loop;
            case T_DOUBLE:          simple = readDouble(); break loop;
            case T_BYTE:            simple = readByte(); break loop;
            case T_SHORT:           simple = readShort(); break loop;
            case T_INT:             simple = readInt(); break loop;
            case T_LONG:            simple = readLong(); break loop;
            case T_STRING:          simple = readString(readUnsignedByte()); break loop;
            case T_STRING_L:        simple = readString(readInt()); break loop;
            case T_BOOLEAN_ARRAY:   simple = readBooleanArray(readUnsignedByte()); break loop;
            case T_BOOLEAN_ARRAY_L: simple = readBooleanArray(readInt()); break loop;
            case T_CHAR_ARRAY:      simple = readCharArray(readUnsignedByte()); break loop;
            case T_CHAR_ARRAY_L:    simple = readCharArray(readInt()); break loop;
            case T_FLOAT_ARRAY:     simple = readFloatArray(readUnsignedByte()); break loop;
            case T_FLOAT_ARRAY_L:   simple = readFloatArray(readInt()); break loop;
            case T_DOUBLE_ARRAY:    simple = readDoubleArray(readUnsignedByte()); break loop;
            case T_DOUBLE_ARRAY_L:  simple = readDoubleArray(readInt()); break loop;
            case T_BYTE_ARRAY:      simple = readByteArray(readUnsignedByte()); break loop;
            case T_BYTE_ARRAY_L:    simple = readByteArray(readInt()); break loop;
            case T_SHORT_ARRAY:     simple = readShortArray(readUnsignedByte()); break loop;
            case T_SHORT_ARRAY_L:   simple = readShortArray(readInt()); break loop;
            case T_INT_ARRAY:       simple = readIntArray(readUnsignedByte()); break loop;
            case T_INT_ARRAY_L:     simple = readIntArray(readInt()); break loop;
            case T_LONG_ARRAY:      simple = readLongArray(readUnsignedByte()); break loop;
            case T_LONG_ARRAY_L:    simple = readLongArray(readInt()); break loop;
            case T_OBJECT_ARRAY:    return readObjectArray(readUnsignedByte(), type);
            case T_OBJECT_ARRAY_L:  return readObjectArray(readInt(), type);
            case T_LIST:            return readList(readUnsignedByte());
            case T_LIST_L:          return readList(readInt());
            case T_SET:             return readSet(readUnsignedByte());
            case T_SET_L:           return readSet(readInt());
            case T_MAP:             return readMap(readUnsignedByte());
            case T_MAP_L:           return readMap(readInt());
            case T_BIG_INTEGER:     simple = readBigInteger(readUnsignedByte()); break loop;
            case T_BIG_INTEGER_L:   simple = readBigInteger(readInt()); break loop;
            case T_BIG_DECIMAL:     return readBigDecimal();
            case T_THROWABLE:       return doReadThrowable();
            case T_STACK_TRACE:     return readStackTraceElement();
            case T_CUSTOM_2:        return mTypeCodeMap.readCustom(this, readUnsignedShort());
            case T_CUSTOM_4:        return mTypeCodeMap.readCustom(this, readInt());

            default:                return mTypeCodeMap.readCustom(this, typeCode);
            }
        }

        stashReference(simple);
 
        return simple;
    }

    @Override
    public final Object readThrowable() throws IOException {
        Object obj = readObject();
        if (obj instanceof Throwable e) {
            CoreUtils.assignTrace(this, e);
        }
        return obj;
    }

    @Override
    public final void skipObject(Consumer<Object> remoteConsumer) throws IOException {
        if (mInRefLookup != null) {
            requireInput(1);
            int pos = mInPos;
            if (mInBuffer[pos] != T_REF_MODE_OFF) {
                readObject();
                return;
            }
            mInRefLookup = null; 
            mInPos = pos + 1;
        }

        while (true) {
            int typeCode = readUnsignedByte();
            switch (typeCode) {
            case T_REF_MODE_ON:  mInRefLookup = new ReferenceLookup(); readObject(); return;
            case T_REF_MODE_OFF: mInRefLookup = null; continue; // not expected
            case T_REFERENCE: case T_BYTE: skipNBytes(1); return;
            case T_REFERENCE_L: case T_FLOAT: case T_INT: skipNBytes(4); return;

            case T_REMOTE: case T_DOUBLE: case T_LONG: skipNBytes(8); return;

            case T_REMOTE_T: accept(remoteConsumer, stubFor(readLong(), readLong())); return;

            case T_REMOTE_TI: {
                long id = readLong();
                long typeId = readLong();
                RemoteInfo info = RemoteInfo.readFrom(this);
                accept(remoteConsumer, stubFor(id, typeId, info));
                return;
            }

            case T_NULL: case T_VOID: case T_OBJECT: case T_TRUE: case T_FALSE: return;
            case T_CHAR: case T_SHORT: skipNBytes(2); return;
            case T_STRING: skipString(readUnsignedByte()); return;
            case T_STRING_L: skipString(readInt()); return;
            case T_BOOLEAN_ARRAY: case T_BYTE_ARRAY: case T_BIG_INTEGER:
                skipNBytes(readUnsignedByte()); return;
            case T_BOOLEAN_ARRAY_L: case T_BYTE_ARRAY_L: case T_BIG_INTEGER_L:
                skipNBytes(readInt()); return;
            case T_CHAR_ARRAY: case T_SHORT_ARRAY: skipNBytes(shl(readUnsignedByte(), 1L)); return;
            case T_CHAR_ARRAY_L: case T_SHORT_ARRAY_L: skipNBytes(shl(readInt(), 1L)); return;
            case T_FLOAT_ARRAY: case T_INT_ARRAY: skipNBytes(shl(readUnsignedByte(), 2L)); return;
            case T_FLOAT_ARRAY_L: case T_INT_ARRAY_L: skipNBytes(shl(readInt(), 2L)); return;
            case T_DOUBLE_ARRAY: case T_LONG_ARRAY: skipNBytes(shl(readUnsignedByte(), 3L)); return;
            case T_DOUBLE_ARRAY_L: case T_LONG_ARRAY_L: skipNBytes(shl(readInt(), 3L)); return;
            case T_OBJECT_ARRAY: skipObjectArray(remoteConsumer, readUnsignedByte()); return;
            case T_OBJECT_ARRAY_L: skipObjectArray(remoteConsumer, readInt()); return;
            case T_LIST: case T_SET: skipObjects(remoteConsumer, readUnsignedByte()); return;
            case T_LIST_L: case T_SET_L: skipObjects(remoteConsumer, readInt()); return;
            case T_MAP: skipObjects(remoteConsumer, shl(readUnsignedByte(), 1L)); return;
            case T_MAP_L: skipObjects(remoteConsumer, shl(readInt(), 1L)); return;
            case T_BIG_DECIMAL: skipNBytes(4); skipObject(remoteConsumer); return;

            // Note: This case isn't expected because Throwables and StackTraceElements are
            // written with references enabled. Handle it just in case.
            case T_THROWABLE: doReadThrowable(); return;
            case T_STACK_TRACE: readStackTraceElement(); return;

            case T_CUSTOM_2:
                mTypeCodeMap.skipCustom(this, remoteConsumer, readUnsignedShort()); return;

            case T_CUSTOM_4: mTypeCodeMap.skipCustom(this, remoteConsumer, readInt()); return;

            default: mTypeCodeMap.skipCustom(this, remoteConsumer, typeCode); return;
            }
        }
    }

    // Workaround a Java language design mistake. When shifting by a long amount, the left
    // operand isn't automatically cast to a long first.
    private static long shl(int value, long amount) {
        return ((long) value) << amount;
    }

    private static void accept(Consumer<Object> remoteConsumer, Object remote) {
        if (remoteConsumer != null) {
            remoteConsumer.accept(remote);
        }
    }

    void skipObjects(Consumer<Object> remoteConsumer, long amount) throws IOException {
        for (int i=0; i<amount; i++) {
            skipObject(remoteConsumer);
        }
    }

    // CorePipe subclass must override this method.
    Object serverFor(long id) throws IOException {
        throw new NoSuchObjectException(id);
    }

    // CorePipe subclass must override this method.
    Object stubFor(long id, long typeId) throws IOException {
        throw new NoSuchObjectException(id);
    }

    // CorePipe subclass must override this method.
    Object stubFor(long id, long typeId, RemoteInfo info) throws IOException {
        throw new NoSuchObjectException(id);
    }

    private Object readReference(int identifier) throws IOException {
        ReferenceLookup refLookup = mInRefLookup;
        if (refLookup == null) {
            throw inputException(new StreamCorruptedException("References are disabled"));
        }
        try {
            return refLookup.find(identifier);
        } catch (IndexOutOfBoundsException e) {
        }
        throw inputException
            (new StreamCorruptedException("Unable to find referenced object: " + identifier));
    }

    /**
     * @return -1 if references aren't enabled
     */
    final int reserveReference() {
        ReferenceLookup refLookup = mInRefLookup;
        return refLookup == null ? - 1: refLookup.reserve();
    }

    /**
     * Does nothing if identifier is -1.
     */
    final void stashReference(int identifier, Object obj) {
        if (identifier != -1) {
            mInRefLookup.stash(identifier, obj);
        }
    }

    /**
     * Does nothing if references aren't enabled.
     */
    private void stashReference(Object obj) {
        ReferenceLookup refLookup = mInRefLookup;
        if (refLookup != null) {
            refLookup.stash(obj);
        }
    }

    /**
     * @param length number of characters to read
     */
    private String readString(int length) throws IOException {
        if (length <= 0) {
            return "";
        }

        final var chars = new char[length];
        int cpos = 0;
        int pos;
        int extra = 0;

        outer: while (true) {
            requireInput(Math.min(length + extra, MAX_BUFFER_SIZE));
            extra = 0;

            final byte[] buf = mInBuffer;
            pos = mInPos;
            final int end = mInEnd;
            final int cstart = cpos;

            chunk: {
                int c;
                while ((c = buf[pos++] & 0xff) <= 127) {
                    chars[cpos++] = (char) c;
                    if (cpos >= chars.length) {
                        break outer;
                    }
                    if (pos >= end) {
                        break chunk;
                    }
                }

                while (true) {
                    switch (c >> 4) {
                    case 0: case 1: case 2: case 3: case 4: case 5: case 6: case 7: {
                        chars[cpos++] = (char) c;
                        break;
                    }
                    case 12: case 13: {
                        if (pos >= end) {
                            // Need two bytes for this character. Backup and read some more.
                            --pos;
                            extra = 1;
                            break chunk;
                        }
                        int c2 = buf[pos++];
                        if ((c2 & 0xc0) != 0x80) {
                            throw inputException(new UTFDataFormatException());
                        }
                        chars[cpos++] = (char) (((c & 0x1f) << 6) | (c2 & 0x3f));
                        break;
                    }
                    case 14: {
                        if (pos + 1 >= end) {
                            // Need three bytes for this character. Backup and read some more.
                            --pos;
                            extra = 2;
                            break chunk;
                        }
                        int c2 = buf[pos++];
                        int c3 = buf[pos++];
                        if ((c2 & 0xc0) != 0x80 || (c3 & 0xc0) != 0x80) {
                            throw inputException(new UTFDataFormatException());
                        }
                        chars[cpos++] = (char)
                            (((c & 0x0f) << 12) | ((c2 & 0x3f) << 6) | (c3 & 0x3f));
                        break;
                    }
                    case 15: {
                        if (pos + 2 >= end) {
                            // Need four bytes for this character. Backup and read some more.
                            // The remaining length already counts two chars for this surrogate
                            // pair, so only two extra bytes are needed to make four. Requesting
                            // more could block forever if this is the end of the message.
                            --pos;
                            extra = 2;
                            break chunk;
                        }
                        int c2 = buf[pos++];
                        int c3 = buf[pos++];
                        int c4 = buf[pos++];
                        if ((c2 & 0xc0) != 0x80 || (c3 & 0xc0) != 0x80 || (c4 & 0xc0) != 0x80) {
                            throw inputException(new UTFDataFormatException());
                        }
                        int cp = ((c & 0x07) << 18) | ((c2 & 0x3f) << 12)
                            | ((c3 & 0x3f) << 6) | (c4 & 0x3f);
                        if (cp >= 0x10000) {
                            // Split into surrogate pair.
                            cp -= 0x10000;
                            chars[cpos++] = (char) (0xd800 | ((cp >> 10) & 0x3ff));
                            chars[cpos++] = (char) (0xdc00 | (cp & 0x3ff));
                        } else {
                            chars[cpos++] = (char) cp;
                        }
                        break;
                    }
                    default:
                        throw inputException(new UTFDataFormatException());
                    }

                    if (cpos >= chars.length) {
                        break outer;
                    }

                    if (pos >= end) {
                        break chunk;
                    }

                    c = buf[pos++] & 0xff;
                }
            }

            mInPos = pos;
            length -= cpos - cstart;
        }

        mInPos = pos;

        return new String(chars);
    }

    /**
     * @param length number of characters to skip
     */
    private void skipString(int length) throws IOException {
        if (length <= 0) {
            return;
        }

        // Because the length encodes the number of characters, the exact number of bytes to
        // skip is unknown. This method ends up looking nearly the same as readString.

        final int clength = length;
        int cpos = 0;
        int pos;
        int extra = 0;

        while (true) {
            requireInput(Math.min(length + extra, MAX_BUFFER_SIZE));
            extra = 0;

            final byte[] buf = mInBuffer;
            pos = mInPos;
            final int end = mInEnd;
            final int cstart = cpos;

            chunk: {
                int c;
                while ((c = buf[pos++] & 0xff) <= 127) {
                    cpos++;
                    if (cpos >= clength) {
                        mInPos = pos;
                        return;
                    }
                    if (pos >= end) {
                        break chunk;
                    }
                }

                while (true) {
                    switch (c >> 4) {
                    case 0: case 1: case 2: case 3: case 4: case 5: case 6: case 7: {
                        cpos++;
                        break;
                    }
                    case 12: case 13: {
                        if (pos >= end) {
                            // Need two bytes for this character. Backup and read some more.
                            --pos;
                            extra = 1;
                            break chunk;
                        }
                        int c2 = buf[pos++];
                        if ((c2 & 0xc0) != 0x80) {
                            throw inputException(new UTFDataFormatException());
                        }
                        cpos++;
                        break;
                    }
                    case 14: {
                        if (pos + 1 >= end) {
                            // Need three bytes for this character. Backup and read some more.
                            --pos;
                            extra = 2;
                            break chunk;
                        }
                        int c2 = buf[pos++];
                        int c3 = buf[pos++];
                        if ((c2 & 0xc0) != 0x80 || (c3 & 0xc0) != 0x80) {
                            throw inputException(new UTFDataFormatException());
                        }
                        cpos++;
                        break;
                    }
                    case 15: {
                        if (pos + 2 >= end) {
                            // Need four bytes for this character. Backup and read some more.
                            // See matching section in readString for more info.
                            --pos;
                            extra = 2;
                            break chunk;
                        }
                        int c2 = buf[pos++];
                        int c3 = buf[pos++];
                        int c4 = buf[pos++];
                        if ((c2 & 0xc0) != 0x80 || (c3 & 0xc0) != 0x80 || (c4 & 0xc0) != 0x80) {
                            throw inputException(new UTFDataFormatException());
                        }
                        int cp = ((c & 0x07) << 18) | ((c2 & 0x3f) << 12)
                            | ((c3 & 0x3f) << 6) | (c4 & 0x3f);
                        if (cp >= 0x10000) {
                            // Split into surrogate pair.
                            //cp -= 0x10000;
                            cpos += 2;
                        } else {
                            cpos++;
                        }
                        break;
                    }
                    default:
                        throw inputException(new UTFDataFormatException());
                    }

                    if (cpos >= clength) {
                        mInPos = pos;
                        return;
                    }

                    if (pos >= end) {
                        break chunk;
                    }

                    c = buf[pos++] & 0xff;
                }
            }

            mInPos = pos;
            length -= cpos - cstart;
        }
    }

    private boolean[] readBooleanArray(int length) throws IOException {
        var array = new boolean[length];

        if (length == 0) {
            return array;
        }

        for (int off = 0;;) {
            requireInput(1);
            byte[] buf = mInBuffer;
            int pos = mInPos;
            int avail = mInEnd - pos;
            while (true) {
                array[off++] = buf[pos++] != 0;
                if (off >= array.length) {
                    mInPos = pos;
                    return array;
                }
                if (--avail <= 0) {
                    mInPos = pos;
                    break;
                }
            }
        }
    }

    private char[] readCharArray(int length) throws IOException {
        var array = new char[length];

        if (length == 0) {
            return array;
        }

        for (int off = 0;;) {
            requireInput(2);
            byte[] buf = mInBuffer;
            int pos = mInPos;
            int avail = mInEnd - pos;
            while (true) {
                array[off++] = (char) (short) cShortArrayBEHandle.get(buf, pos);
                pos += 2;
                if (off >= array.length) {
                    mInPos = pos;
                    return array;
                }
                if ((avail -= 2) < 2) {
                    mInPos = pos;
                    break;
                }
            }
        }
    }

    private float[] readFloatArray(int length) throws IOException {
        var array = new float[length];

        if (length == 0) {
            return array;
        }

        for (int off = 0;;) {
            requireInput(4);
            byte[] buf = mInBuffer;
            int pos = mInPos;
            int avail = mInEnd - pos;
            while (true) {
                array[off++] = Float.intBitsToFloat((int) cIntArrayBEHandle.get(buf, pos));
                pos += 4;
                if (off >= array.length) {
                    mInPos = pos;
                    return array;
                }
                if ((avail -= 4) < 4) {
                    mInPos = pos;
                    break;
                }
            }
        }
    }

    private double[] readDoubleArray(int length) throws IOException {
        var array = new double[length];

        if (length == 0) {
            return array;
        }

        for (int off = 0;;) {
            requireInput(8);
            byte[] buf = mInBuffer;
            int pos = mInPos;
            int avail = mInEnd - pos;
            while (true) {
                array[off++] = Double.longBitsToDouble((long) cLongArrayBEHandle.get(buf, pos));
                pos += 8;
                if (off >= array.length) {
                    mInPos = pos;
                    return array;
                }
                if ((avail -= 8) < 8) {
                    mInPos = pos;
                    break;
                }
            }
        }
    }

    private byte[] readByteArray(int length) throws IOException {
        var array = new byte[length];
        readFully(array);
        return array;
    }

    private short[] readShortArray(int length) throws IOException {
        var array = new short[length];

        if (length == 0) {
            return array;
        }

        for (int off = 0;;) {
            requireInput(2);
            byte[] buf = mInBuffer;
            int pos = mInPos;
            int avail = mInEnd - pos;
            while (true) {
                array[off++] = (short) cShortArrayBEHandle.get(buf, pos);
                pos += 2;
                if (off >= array.length) {
                    mInPos = pos;
                    return array;
                }
                if ((avail -= 2) < 2) {
                    mInPos = pos;
                    break;
                }
            }
        }
    }

    private int[] readIntArray(int length) throws IOException {
        var array = new int[length];

        if (length == 0) {
            return array;
        }

        for (int off = 0;;) {
            requireInput(4);
            byte[] buf = mInBuffer;
            int pos = mInPos;
            int avail = mInEnd - pos;
            while (true) {
                array[off++] = (int) cIntArrayBEHandle.get(buf, pos);
                pos += 4;
                if (off >= array.length) {
                    mInPos = pos;
                    return array;
                }
                if ((avail -= 4) < 4) {
                    mInPos = pos;
                    break;
                }
            }
        }
    }

    private long[] readLongArray(int length) throws IOException {
        var array = new long[length];

        if (length == 0) {
            return array;
        }

        for (int off = 0;;) {
            requireInput(8);
            byte[] buf = mInBuffer;
            int pos = mInPos;
            int avail = mInEnd - pos;
            while (true) {
                array[off++] = (long) cLongArrayBEHandle.get(buf, pos);
                pos += 8;
                if (off >= array.length) {
                    mInPos = pos;
                    return array;
                }
                if ((avail -= 8) < 8) {
                    mInPos = pos;
                    break;
                }
            }
        }
    }

    private Object[] readObjectArray(int length, Class<?> type) throws IOException {
        Object[] array;
        Class<?> componentType = null;

        int componentTypeCode = readTypeCode();

        switch (componentTypeCode) {
        case T_REMOTE: case T_REMOTE_T: case T_OBJECT: {
            if (type == null || !type.isArray() ||
                (componentType = type.getComponentType()).isPrimitive())
            {
                array = new Object[length];
            } else {
                array = (Object[]) Array.newInstance(componentType, length);
            }
            break;
        }

        case T_TRUE: case T_FALSE: array = new Boolean[length]; break;
        case T_CHAR: array = new Character[length]; break;
        case T_FLOAT: array = new Float[length]; break;
        case T_DOUBLE: array = new Double[length]; break;
        case T_BYTE: array = new Byte[length]; break;
        case T_SHORT: array = new Short[length]; break;
        case T_INT: array = new Integer[length]; break;
        case T_LONG: array = new Long[length]; break;
        case T_STRING: case T_STRING_L: array = new String[length]; break;
        case T_BOOLEAN_ARRAY: case T_BOOLEAN_ARRAY_L: array = new boolean[length][]; break;
        case T_CHAR_ARRAY: case T_CHAR_ARRAY_L: array = new char[length][]; break;
        case T_FLOAT_ARRAY: case T_FLOAT_ARRAY_L: array = new float[length][]; break;
        case T_DOUBLE_ARRAY: case T_DOUBLE_ARRAY_L: array = new double[length][]; break;
        case T_BYTE_ARRAY: case T_BYTE_ARRAY_L: array = new byte[length][]; break;
        case T_SHORT_ARRAY: case T_SHORT_ARRAY_L: array = new short[length][]; break;
        case T_INT_ARRAY: case T_INT_ARRAY_L: array = new int[length][]; break;
        case T_LONG_ARRAY: case T_LONG_ARRAY_L: array = new long[length][]; break;

        case T_OBJECT_ARRAY: case T_OBJECT_ARRAY_L: {
            componentTypeCode = readTypeCode();
            int extraDims = readUnsignedByte();

            select: {
                if (type != null && type.isArray() &&
                    !(componentType = type.getComponentType()).isPrimitive())
                {
                    int dims = 0;
                    Class<?> c = componentType;
                    while (c.isArray()) {
                        dims++;
                        c = c.getComponentType();
                    }

                    if (dims == extraDims) {
                        break select;
                    }
                }

                componentType = mTypeCodeMap.typeClass(componentTypeCode);

                while (--extraDims >= 0) {
                    componentType = componentType.arrayType();
                }
            }

            array = (Object[]) Array.newInstance(componentType, length);
            break;
        }

        case T_LIST: case T_LIST_L: array = new List[length]; break;
        case T_SET: case T_SET_L: array = new Set[length]; break;
        case T_MAP: case T_MAP_L: array = new Map[length]; break;
        case T_BIG_INTEGER: case T_BIG_INTEGER_L: array = new BigInteger[length]; break;
        case T_BIG_DECIMAL: array = new BigDecimal[length]; break;
        case T_THROWABLE: array = new Throwable[length]; break;
        case T_STACK_TRACE: array = new StackTraceElement[length]; break;

        default:
            if (type == null || !type.isArray() ||
                (componentType = type.getComponentType()).isPrimitive())
            {
                componentType = mTypeCodeMap.typeClass(componentTypeCode);
            }
            array = (Object[]) Array.newInstance(componentType, length);
            break;
        }

        stashReference(array);

        for (int i=0; i<array.length; i++) {
            try {
                array[i] = readObject(componentType);
            } catch (ArrayStoreException e) {
                var ex = new InvalidObjectException("Malformed object array");
                ex.initCause(e);
                throw inputException(ex);
            }
        }

        return array;
    }

    private void skipObjectArray(Consumer<Object> remoteConsumer, int length) throws IOException {
        int componentTypeCode = readTypeCode();
        if (componentTypeCode == T_OBJECT_ARRAY || componentTypeCode == T_OBJECT_ARRAY_L) {
            readTypeCode(); // componentTypeCode
            skipNBytes(1); // extraDims
        }
        skipObjects(remoteConsumer, length);
    }

    private int readTypeCode() throws IOException {
        int typeCode = readUnsignedByte();
        if (typeCode == T_CUSTOM_2) {
            typeCode = readUnsignedShort();
        } else if (typeCode == T_CUSTOM_4) {
            typeCode = readInt();
        }
        return typeCode;
    }

    private List<?> readList(int length) throws IOException {
        var list = new ArrayList<Object>(length);
        stashReference(list);
        for (int i=0; i<length; i++) {
            list.add(readObject());
        }
        return list;
    }

    private Set<?> readSet(int length) throws IOException {
        var set = new LinkedHashSet<Object>(hashCapacity(length));
        stashReference(set);
        for (int i=0; i<length; i++) {
            set.add(readObject());
        }
        return set;
    }

    private Map<?,?> readMap(int length) throws IOException {
        var map = new LinkedHashMap<Object, Object>(hashCapacity(length));
        stashReference(map);
        for (int i=0; i<length; i++) {
            map.put(readObject(), readObject());
        }
        return map;
    }

    private static int hashCapacity(int length) {
        return (int) Math.ceil(length / 0.75f);
    }

    private BigInteger readBigInteger(int length) throws IOException {
        return new BigInteger(readByteArray(length));
    }

    private BigDecimal readBigDecimal() throws IOException {
        // Reserve before reading the unscaled value, to match the order used by the writer.
        int identifier = reserveReference();
        int scale = readInt();
        var unscaled = new BigInteger((byte[]) readObject());
        var value = new BigDecimal(unscaled, scale);
        stashReference(identifier, value);
        return value;
    }

    private Throwable doReadThrowable() throws IOException {
        int format = readUnsignedByte();
        if (format != 1) {
            throw inputException(new InvalidObjectException("Unknown format: " + format));
        }

        int identifier = reserveReference();

        var className = (String) readObject();
        var message = (String) readObject();
        var trace = (StackTraceElement[]) readObject();
        var cause = (Throwable) readObject();

        Throwable t;

        try {
            reconstruct: {
                Class<?> exClass = loadClass(className);

                // Check if the class is a Throwable before attempting to construct it.
                if (!Throwable.class.isAssignableFrom(exClass)) {
                    throw new ClassCastException();
                }

                if (message == null) {
                    try {
                        t = (Throwable) exClass.getConstructor().newInstance();
                        break reconstruct;
                    } catch (Exception e) {
                    }

                }
                try {
                    t = (Throwable) exClass.getConstructor(String.class).newInstance(message);
                    break reconstruct;
                } catch (Exception e) {
                }

                t = (Throwable) exClass.getConstructor(String.class, Throwable.class)
                    .newInstance(message, cause);
                cause = null;
            }
        } catch (Exception e) {
            // Construct a generic exception instead.
            if (message == null) {
                message = className;
            } else {
                message = className + ": " + message;
            }
            t = new Exception(message);
        } catch (Throwable e) {
            try {
                // Attempt to skip the suppressed Throwables.
                skipObject(null);
            } catch (Throwable e2) {
                // Ignore.
            }
            throw e;
        }

        stashReference(identifier, t);

        if (trace == null) {
            trace = new StackTraceElement[0];
        }

        t.setStackTrace(trace);

        if (cause != null) {
            try {
                t.initCause(cause);
            } catch (Exception e) {
            }
        }

        // Must read the suppressed Throwables after the root Throwable has been stashed, in
        // case they refer back to it in a cycle.
        var suppressed = (Throwable[]) readObject();

        if (suppressed != null) {
            for (Throwable s : suppressed) {
                t.addSuppressed(s);
            }
        }

        return t;
    }

    private StackTraceElement readStackTraceElement() throws IOException {
        int format = readUnsignedByte();
        if (format != 1) {
            throw inputException(new InvalidObjectException("Unknown format: " + format));
        }

        int identifier = reserveReference();

        var classLoaderName = (String) readObject();
        var moduleName = (String) readObject();
        var moduleVersion = (String) readObject();
        var declaringClass = (String) readObject();
        var methodName = (String) readObject();
        var fileName = (String) readObject();
        int lineNumber = readInt();

        var trace = new StackTraceElement(classLoaderName, moduleName, moduleVersion,
                                          declaringClass, methodName, fileName, lineNumber);

        stashReference(identifier, trace);

        return trace;
    }

    @Override
    public <T> T readDecode(T object, int length, Decoder<T> decoder) throws IOException {
        if (length <= MAX_BUFFER_SIZE) {
            requireInput(length);
            object = decoder.decode(object, length, mInBuffer, mInPos);
            mInPos += length;
            return object;
        } else {
            return decoder.decode(object, length, this);
        }
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        int amt = dst.remaining();
        if (amt <= 0) {
            return 0;
        }
        requireInput(1);
        int pos = mInPos;
        amt = Math.min(amt, mInEnd - pos);
        dst.put(mInBuffer, pos, amt);
        mInPos = pos + amt;
        return amt;
    }

    // CorePipe subclass must override this method.
    Class<?> loadClass(String name) throws ClassNotFoundException {
        return Class.forName(name);
    }

    private void requireInput(int required) throws IOException {
        int avail = available();
        if ((required -= avail) > 0) {
            requireInput(required, avail);
        }
    }

    private void requireInput(int required, int avail) throws IOException {
        byte[] buf = mInBuffer;
        int end = mInEnd;
        int tail = buf.length - end;
        if (tail < required) {
            // Shift buffer contents to make room.
            System.arraycopy(buf, mInPos, buf, 0, avail);
            mInPos = 0;
            mInEnd = end = avail;
            tail = buf.length - end;
        }

        try {
            while (true) {
                avail = doRead(buf, end, tail);
                if (avail <= 0) {
                    throw noMoreInput();
                }
                end += avail;
                mInEnd = end;
                required -= avail;
                if (required <= 0) {
                    break;
                }
                buf = mInBuffer;
                tail = buf.length - end;
            }
        } catch (IOException e) {
            throw inputException(e);
        }
    }

    /**
     * Note: mInBuffer instance can be replaced as a side effect.
     */
    private int doRead(byte[] buf, int offset, int length) throws IOException {
        int amt = mSourceIn.read(buf, offset, length);
        if (amt == length && buf.length < MAX_BUFFER_SIZE) {
            // Filled the buffer, so try to expand it for the next time.
            expandInBuffer(buf);
        }
        return amt;
    }

    private void expandInBuffer(byte[] buf) {
        try {
            int newLength = Math.min(buf.length << 1, MAX_BUFFER_SIZE);
            mInBuffer = Arrays.copyOf(buf, newLength);
        } catch (OutOfMemoryError e) {
        }
    }

    @Override
    public final void write(int b) throws IOException {
        requireOutput(1);
        int end = mOutEnd;
        mOutBuffer[end++] = (byte) b;
        mOutEnd = end;
    }

    @Override
    public final void write(byte[] b) throws IOException {
        write(b, 0, b.length);
    }

    @Override
    public final void write(byte[] b, int off, int len) throws IOException {
        byte[] buf = mOutBuffer;
        int end = mOutEnd;

        makeRoom: {
            if (end != 0) {
                // The buffer isn't empty.

                int avail = buf.length - end;

                if (len <= avail) {
                    // The amount to write fits entirely in the available buffer space.
                    break makeRoom;
                }

                if (buf.length < MAX_BUFFER_SIZE) {
                    avail = expand(end, len);
                    buf = mOutBuffer;
                    if (len <= avail) {
                        // The amount to write fits entirely in the available buffer space.
                        break makeRoom;
                    }
                }

                // Copy what fits and flush.
                System.arraycopy(b, off, buf, end, avail);
                off += avail;
                len -= avail;
                sourceWrite(buf, 0, buf.length);
                mOutEnd = end = 0;
            }

            // The buffer is empty.

            if (len >= MAX_BUFFER_SIZE) {
                // Bypass the buffer entirely.
                sourceWrite(b, off, len);
                return;
            }

            if (len > buf.length) {
                // Expand the buffer.
                mOutBuffer = buf = new byte[CoreUtils.roundUpPower2(len)];
            }
        }

        System.arraycopy(b, off, buf, end, len);
        mOutEnd = end + len;
    }

    @Override
    public final void writeBoolean(boolean v) throws IOException {
        write(v ? 1 : 0);
    }

    @Override
    public final void writeByte(int v) throws IOException {
        write(v);
    }

    @Override
    public final void writeShort(int v) throws IOException {
        requireOutput(2);
        int end = mOutEnd;
        cShortArrayBEHandle.set(mOutBuffer, end, (short) v);
        mOutEnd = end + 2;
    }

    @Override
    public final void writeChar(int v) throws IOException {
        writeShort(v);
    }

    @Override
    public final void writeInt(int v) throws IOException {
        requireOutput(4);
        int end = mOutEnd;
        cIntArrayBEHandle.set(mOutBuffer, end, (int) v);
        mOutEnd = end + 4;
    }

    @Override
    public final void writeLong(long v) throws IOException {
        requireOutput(8);
        int end = mOutEnd;
        cLongArrayBEHandle.set(mOutBuffer, end, (long) v);
        mOutEnd = end + 8;
    }

    @Override
    public final void writeFloat(float v) throws IOException {
        writeInt(Float.floatToRawIntBits(v));
    }

    @Override
    public final void writeDouble(double v) throws IOException {
        writeLong(Double.doubleToRawLongBits(v));
    }

    @Override
    public final void writeBytes(String v) throws IOException {
        // This method is unlikely to be called, so don't bother optimizing it.
        int len = v.length();
        for (int i=0; i<len; i++) {
            write(v.charAt(i));
        }
    }

    @Override
    public final void writeChars(String v) throws IOException {
        // This method is unlikely to be called, so don't bother optimizing it.
        int len = v.length();
        for (int i=0; i<len; i++) {
            writeChar(v.charAt(i));
        }
    }

    @Override
    public final void writeUTF(String v) throws IOException {
        int strLen = v.length();
        int utfLen = strLen;

        for (int i=0; i<strLen; i++) {
            int c = v.charAt(i);
            if (c >= 0x80) {
                if (c <= 0x7ff) {
                    utfLen++;
                } else {
                    if (c >= 0xd800 && c <= 0xdbff) {
                        // Found a high surrogate. Verify that surrogate pair is
                        // well-formed. Low surrogate must follow high surrogate.
                        if (i + 1 < strLen) {
                            int c2 = v.charAt(i + 1);
                            if (c2 >= 0xdc00 && c2 <= 0xdfff) {
                                i++;
                            }
                        }
                    }
                    utfLen += 2;
                }
            }
        }

        if (utfLen > 65535) {
            throw new UTFDataFormatException();
        }

        writeShort(utfLen);

        byte[] buf = mOutBuffer;
        int end = mOutEnd;
        int avail = buf.length - end;

        if (utfLen > avail && buf.length < MAX_BUFFER_SIZE) {
            avail = expand(end, utfLen);
            buf = mOutBuffer;
        }

        int pos = 0;

        while (utfLen > avail) {
            // Not enough space in the buffer, so write it out in chunks.
            if (avail < 100) {
                // Flush to make room. Do it before no space is available, so as not to make a
                // bunch of tiny calls to the encodeUTF method.
                sourceWrite(buf, 0, end);
                mOutEnd = end = 0;
                avail = buf.length;
            } else {
                // Encode using a third of the available space, which is guaranteed to fit.
                pos = encodeUTF(v, pos, pos + (avail / 3));
                int newEnd = mOutEnd;
                utfLen -= newEnd - end;
                end = newEnd;
                avail = buf.length - end;
            }
        }

        encodeUTF(v, pos, strLen);
    }

    /**
     * Note: Caller must ensure that mOutBuffer has enough space.
     *
     * @param from string start index, inclusive
     * @param to string end index, exclusive; if last character is a high surrogate, then end
     * index is inclusive in order to access the low surrogate
     * @return updated from position
     */
    private int encodeUTF(String v, int from, int to) {
        byte[] buf = mOutBuffer;
        int end = mOutEnd;

        for (; from < to; from++) {
            int c = v.charAt(from);
            if (c >= 0x80) {
                break;
            }
            buf[end++] = (byte) c;
        }

        loop: for (; from < to; from++) {
            int c = v.charAt(from);
            if (c < 0x80) {
                buf[end++] = (byte) c;
            } else if (c < 0x800) {
                buf[end++] = (byte) (0xc0 | ((c >> 6) & 0x1f));
                buf[end++] = (byte) (0x80 | (c & 0x3f));
            } else {
                pair: {
                    check: if (c >= 0xd800 && c <= 0xdbff) {
                        // Found a high surrogate. Verify that surrogate pair is
                        // well-formed. Low surrogate must follow high surrogate.
                        if (from + 1 >= v.length()) {
                            break check;
                        }
                        int c2 = v.charAt(from + 1);
                        if (c2 >= 0xdc00 && c2 <= 0xdfff) {
                            c = 0x10000 + (((c & 0x3ff) << 10) | (c2 & 0x3ff));
                            from++;
                            buf[end++] = (byte) (0xf0 | (c >> 18));
                            buf[end++] = (byte) (0x80 | ((c >> 12) & 0x3f));
                            break pair;
                        }
                    }
                    buf[end++] = (byte) (0xe0 | (c >> 12));
                }
                buf[end++] = (byte) (0x80 | ((c >> 6) & 0x3f));
                buf[end++] = (byte) (0x80 | (c & 0x3f));
            }
        }

        mOutEnd = end;

        return from;
    }

    @Override
    public final void writeObject(Object v) throws IOException {
        if (v == null) {
            writeNull();
        } else {
            mTypeCodeMap.write(this, v);
        }
    }

    static IllegalArgumentException unsupported(Class<?> clazz) {
        return new IllegalArgumentException("Unsupported object type: " + clazz.getName());
    }

    /**
     * @param stub non-null stub
     */
    // CorePipe subclass must override this method.
    void writeStub(Stub stub) throws IOException {
        throw unsupported(stub.getClass());
    }

    /**
     * @param server non-null server side object
     */
    // CorePipe subclass must override this method.
    void writeSkeleton(Object server) throws IOException {
        throw unsupported(server.getClass());
    }

    /**
     * @param v non-null
     */
    final void writePlainObject(Object v) throws IOException {
        if (!tryWriteReference(v)) {
            write(T_OBJECT);
        }
    }

    /**
     * @param v non-null
     */
    final void writeBooleanObj(Boolean v) throws IOException {
        write(v ? T_TRUE : T_FALSE);
    }

    /**
     * @param v non-null
     */
    final void writeCharObj(Character v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(3);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_CHAR;
            cShortArrayBEHandle.set(buf, end, (short) v.charValue());
            mOutEnd = end + 2;
        }
    }

    /**
     * @param v non-null
     */
    final void writeFloatObj(Float v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(5);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_FLOAT;
            cIntArrayBEHandle.set(buf, end, Float.floatToRawIntBits(v.floatValue()));
            mOutEnd = end + 4;
        }
    }

    /**
     * @param v non-null
     */
    final void writeDoubleObj(Double v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(9);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_DOUBLE;
            cLongArrayBEHandle.set(buf, end, Double.doubleToRawLongBits(v.doubleValue()));
            mOutEnd = end + 8;
        }
    }

    /**
     * @param v non-null
     */
    final void writeByteObj(Byte v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(2);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_BYTE;
            buf[end++] = v.byteValue();
            mOutEnd = end;
        }
    }

    /**
     * @param v non-null
     */
    final void writeShortObj(Short v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(3);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_SHORT;
            cShortArrayBEHandle.set(buf, end, (short) v.shortValue());
            mOutEnd = end + 2;
        }
    }

    /**
     * @param v non-null
     */
    final void writeIntObj(Integer v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(5);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_INT;
            cIntArrayBEHandle.set(buf, end, v.intValue());
            mOutEnd = end + 4;
        }
    }

    /**
     * @param v non-null
     */
    final void writeLongObj(Long v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(9);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_LONG;
            cLongArrayBEHandle.set(buf, end, v.longValue());
            mOutEnd = end + 8;
        }
    }

    /**
     * @param v non-null
     */
    final void writeString(String v) throws IOException {
        if (tryWriteReference(v)) {
            return;
        }

        int strLen = v.length();

        if (strLen < 256) {
            requireOutput(2 + strLen * 3);
            byte[] buf = mOutBuffer;
            int end = mOutEnd;
            buf[end++] = T_STRING;
            buf[end++] = (byte) strLen;
            mOutEnd = end;
            encodeUTF(v, 0, strLen);
            return;
        }

        byte[] buf = mOutBuffer;        
        int end = mOutEnd;
        long avail = buf.length - end;
        long maxLen = 5L + strLen * 3L;

        if (maxLen > avail && buf.length < MAX_BUFFER_SIZE) {
            expand(end, (int) Math.min(maxLen, MAX_BUFFER_SIZE));
        }

        requireOutput(5);        
        end = mOutEnd;
        buf = mOutBuffer;
        buf[end++] = T_STRING_L;
        cIntArrayBEHandle.set(buf, end, strLen);
        end += 4;
        mOutEnd = end;
        avail = buf.length - end;
        maxLen -= 5; // header is now finished

        int pos = 0;

        while (maxLen > avail) {
            // Not enough space in the buffer, so write it out in chunks.
            if (avail < 100) {
                // Flush to make room. Do it before no space is available, so as not to make a
                // bunch of tiny calls to the encodeUTF method.
                sourceWrite(buf, 0, end);
                mOutEnd = end = 0;
                avail = buf.length;
            } else {
                // Encode using a third of the available space, which is guaranteed to fit.
                int chunk = (int) (avail / 3);
                int start = pos;
                pos = encodeUTF(v, pos, pos + chunk);
                maxLen -= (pos - start) * 3L;
                end = mOutEnd;
                avail = buf.length - end;
            }
        }

        encodeUTF(v, pos, strLen);
    }

    /**
     * @param v non-null
     */
    final void writeBooleanA(boolean[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_BOOLEAN_ARRAY, v.length);

            if (v.length > 0) for (int off = 0;;) {
                requireOutput(1);
                byte[] buf = mOutBuffer;
                int end = mOutEnd;
                while (true) {
                    buf[end++] = v[off++] ? (byte) 1 : (byte) 0;
                    if (off >= v.length) {
                        mOutEnd = end;
                        return;
                    }
                    if (end + 1 > buf.length) {
                        mOutEnd = end;
                        break;
                    }
                }
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeCharA(char[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_CHAR_ARRAY, v.length);

            if (v.length > 0) for (int off = 0;;) {
                requireOutput(2);
                byte[] buf = mOutBuffer;
                int end = mOutEnd;
                while (true) {
                    cShortArrayBEHandle.set(buf, end, (short) v[off++]);
                    end += 2;
                    if (off >= v.length) {
                        mOutEnd = end;
                        return;
                    }
                    if (end + 2 > buf.length) {
                        mOutEnd = end;
                        break;
                    }
                }
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeFloatA(float[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_FLOAT_ARRAY, v.length);

            if (v.length > 0) for (int off = 0;;) {
                requireOutput(4);
                byte[] buf = mOutBuffer;
                int end = mOutEnd;
                while (true) {
                    cIntArrayBEHandle.set(buf, end, Float.floatToRawIntBits(v[off++]));
                    end += 4;
                    if (off >= v.length) {
                        mOutEnd = end;
                        return;
                    }
                    if (end + 4 > buf.length) {
                        mOutEnd = end;
                        break;
                    }
                }
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeDoubleA(double[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_DOUBLE_ARRAY, v.length);

            if (v.length > 0) for (int off = 0;;) {
                requireOutput(8);
                byte[] buf = mOutBuffer;
                int end = mOutEnd;
                while (true) {
                    cLongArrayBEHandle.set(buf, end, Double.doubleToRawLongBits(v[off++]));
                    end += 8;
                    if (off >= v.length) {
                        mOutEnd = end;
                        return;
                    }
                    if (end + 8 > buf.length) {
                        mOutEnd = end;
                        break;
                    }
                }
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeByteA(byte[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_BYTE_ARRAY, v.length);
            write(v);
        }
    }

    /**
     * @param v non-null
     */
    final void writeShortA(short[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_SHORT_ARRAY, v.length);

            if (v.length > 0) for (int off = 0;;) {
                requireOutput(2);
                byte[] buf = mOutBuffer;
                int end = mOutEnd;
                while (true) {
                    cShortArrayBEHandle.set(buf, end, v[off++]);
                    end += 2;
                    if (off >= v.length) {
                        mOutEnd = end;
                        return;
                    }
                    if (end + 2 > buf.length) {
                        mOutEnd = end;
                        break;
                    }
                }
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeIntA(int[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_INT_ARRAY, v.length);

            if (v.length > 0) for (int off = 0;;) {
                requireOutput(4);
                byte[] buf = mOutBuffer;
                int end = mOutEnd;
                while (true) {
                    cIntArrayBEHandle.set(buf, end, v[off++]);
                    end += 4;
                    if (off >= v.length) {
                        mOutEnd = end;
                        return;
                    }
                    if (end + 4 > buf.length) {
                        mOutEnd = end;
                        break;
                    }
                }
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeLongA(long[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_LONG_ARRAY, v.length);

            if (v.length > 0) for (int off = 0;;) {
                requireOutput(8);
                byte[] buf = mOutBuffer;
                int end = mOutEnd;
                while (true) {
                    cLongArrayBEHandle.set(buf, end, v[off++]);
                    end += 8;
                    if (off >= v.length) {
                        mOutEnd = end;
                        return;
                    }
                    if (end + 8 > buf.length) {
                        mOutEnd = end;
                        break;
                    }
                }
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeObjectA(Object[] v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_OBJECT_ARRAY, v.length);

            Class componentType = v.getClass().getComponentType();
            int componentTypeCode = mTypeCodeMap.writeTypeCode(this, componentType);

            if (componentTypeCode == T_OBJECT_ARRAY) {
                int extraDims = 0;
                while (true) {
                    Class subType = componentType.getComponentType();
                    if (!subType.isArray()) {
                        if (!subType.isPrimitive()) {
                            componentType = subType;
                            extraDims++;
                        }
                        break;
                    }
                    componentType = subType;
                    extraDims++;
                }
                mTypeCodeMap.writeTypeCode(this, componentType);
                write(extraDims);
            }

            for (int i=0; i<v.length; i++) {
                writeObject(v[i]);
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeList(List<?> v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_LIST, v.size());
            for (Object e : v) {
                writeObject(e);
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeSet(Set<?> v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_SET, v.size());
            for (Object e : v) {
                writeObject(e);
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeMap(Map<?,?> v) throws IOException {
        if (!tryWriteReference(v)) {
            writeVarTypeCode(T_MAP, v.size());
            for (Map.Entry<?,?> e : v.entrySet()) {
                writeObject(e.getKey());
                writeObject(e.getValue());
            }
        }
    }

    /**
     * @param v non-null
     */
    final void writeBigInteger(BigInteger v) throws IOException {
        if (!tryWriteReference(v)) {
            byte[] bytes = v.toByteArray();
            writeVarTypeCode(T_BIG_INTEGER, bytes.length);
            write(bytes);
        }
    }

    /**
     * @param v non-null
     */
    final void writeBigDecimal(BigDecimal v) throws IOException {
        if (!tryWriteReference(v)) {
            requireOutput(5);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = T_BIG_DECIMAL;
            cIntArrayBEHandle.set(buf, end, v.scale());
            mOutEnd = end + 4;
            writeObject(v.unscaledValue().toByteArray());
        }
    }

    /**
     * @param v non-null
     */
    final void writeThrowable(Throwable v) throws IOException {
        enableReferences();
        try {
            if (!tryWriteReference(v)) {
                writeShort((T_THROWABLE << 8) | 1); // type code and encoding format
                writeObject(v.getClass().getName());
                writeObject(v.getMessage());
                writeObject(v.getStackTrace());
                writeObject(v.getCause());
                writeObject(v.getSuppressed());
            }
        } finally {
            disableReferences();
        }
    }

    /**
     * @param v non-null
     */
    final void writeStackTraceElement(StackTraceElement v) throws IOException {
        enableReferences();
        try {
            if (!tryWriteReference(v)) {
                writeShort((T_STACK_TRACE << 8) | 1); // type code and encoding format
                writeObject(v.getClassLoaderName());
                writeObject(v.getModuleName());
                writeObject(v.getModuleVersion());
                writeObject(v.getClassName());
                writeObject(v.getMethodName());
                writeObject(v.getFileName());
                writeInt(v.getLineNumber());
            }
        } finally {
            disableReferences();
        }
    }

    /**
     * Writes a small or large type code, depending on the size of the given unsigned value
     * which is written immediately after the type code.
     *
     * @param typeCode base type code; one is added to the type code if the value doesn't fit
     * in one byte
     */
    private void writeVarTypeCode(int typeCode, int value) throws IOException {
        if ((value & 0xffff_ff00) == 0) {
            requireOutput(2);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = (byte) typeCode;
            buf[end++] = (byte) value;
            mOutEnd = end;
        } else {
            requireOutput(5);
            int end = mOutEnd;
            byte[] buf = mOutBuffer;
            buf[end++] = (byte) (typeCode + 1);
            cIntArrayBEHandle.set(buf, end, value);
            mOutEnd = end + 4;
        }
    }

    @Override
    public final void writeNull() throws IOException {
        ReferenceMap refMap = mOutRefMap;
        if (refMap == null || !refMap.isDisabled()) {
            write(T_NULL);
        } else {
            writeShort((T_REF_MODE_OFF << 8) | T_NULL);
            mOutRefMap = null;
        }
    }

    @Override
    public <T> void writeEncode(T object, int length, Encoder<T> encoder) throws IOException {
        if (length <= MAX_BUFFER_SIZE) {
            requireOutput(length);
            mOutEnd = encoder.encode(object, length, mOutBuffer, mOutEnd);
        } else {
            encoder.encode(object, length, this);
        }
    }

    @Override
    public final long transferTo(OutputStream out, long n) throws IOException {
        if (n <= 0) {
            return 0;
        }

        int avail = available();

        if (avail <= 0) {
            avail = doRead(mInBuffer, 0, mInBuffer.length);
            if (avail <= 0) {
                return 0;
            }
            mInPos = 0;
            mInEnd = avail;
        }

        long total = 0;

        while (true) {
            int len = (int) Math.min(avail, n);
            out.write(mInBuffer, mInPos, len);
            mInPos += len;
            total += len;
            n -= len;
            if (n <= 0) {
                return total;
            }
            avail = doRead(mInBuffer, 0, mInBuffer.length);
            if (avail <= 0) {
                return total;
            }
            mInPos = 0;
            mInEnd = avail;
        }
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        int amt = src.remaining();
        if (amt <= 0) {
            return amt;
        }

        while (true) {
            byte[] buf = mOutBuffer;
            int end = mOutEnd;
            int avail = buf.length - end;

            if (amt < avail) {
                src.get(buf, end, amt);
                mOutEnd = end + amt;
                return amt;
            }

            if (amt > avail && buf.length < MAX_BUFFER_SIZE) {
                expand(end, amt - avail);
                continue;
            }

            src.get(buf, end, avail);
            sourceWrite(buf, 0, buf.length);
            mOutEnd = 0;
            return avail;
        }
    }

    /**
     * @param v non-null
     * @return true if an object reference was written
     */
    boolean tryWriteReference(Object v) throws IOException {
        ReferenceMap refMap = mOutRefMap;
        if (refMap == null) {
            return false;
        } else {
            return tryWriteReference(refMap, v);
        }
    }

    /**
     * @param refMap must not be null
     * @param v non-null
     * @return true if an object reference was written
     */
    private boolean tryWriteReference(ReferenceMap refMap, Object v) throws IOException {
        if (refMap.isDisabled()) {
            write(T_REF_MODE_OFF);
            mOutRefMap = null;
            return false;
        }

        if (refMap.isEmpty()) {
            write(T_REF_MODE_ON);
        }

        int identifier = refMap.add(v);
        if (identifier < 0) {
            return false;
        } else {
            writeVarTypeCode(T_REFERENCE, identifier);
            return true;
        }
    }

    /**
     * If necessary, writes T_REF_MODE_OFF before writing an object.
     */
    protected void refModeOffIfDisabled() throws IOException {
        ReferenceMap refMap = mOutRefMap;
        if (refMap != null && refMap.isDisabled()) {
            write(T_REF_MODE_OFF);
            mOutRefMap = null;
        }
    }

    @Override
    public final SocketAddress localAddress() {
        return mLocalAddress;
    }

    @Override
    public final SocketAddress remoteAddress() {
        return mRemoteAddress;
    }

    @Override
    public final void enableReferences() {
        ReferenceMap refMap = mOutRefMap;
        if (refMap == null) {
            mOutRefMap = new ReferenceMap();
        } else {
            refMap.enable();
        }
    }

    @Override
    public final boolean disableReferences() {
        ReferenceMap refMap = mOutRefMap;
        if (refMap == null) {
            throw new IllegalStateException("Not enabled");
        } else {
            return refMap.disable() == 0;
        }
    }

    @Override
    public final InputStream inputStream() {
        In in = mIn;
        if (in == null) {
            mIn = in = new In();
        }
        return in;
    }

    @Override
    public final OutputStream outputStream() {
        Out out = mOut;
        if (out == null) {
            mOut = out = new Out();
        }
        return out;
    }

    @Override
    public final void flush() throws IOException {
        if (mOutEnd != 0) {
            sourceWrite(mOutBuffer, 0, mOutEnd);
            mOutEnd = 0;
        }
    }

    final void requireOutput(int required) throws IOException {
        int avail = mOutBuffer.length - mOutEnd;
        if (avail < required) {
            expandOrFlush(required);
        }
    }

    private void expandOrFlush(int required) throws IOException {
        byte[] buf = mOutBuffer;
        int end = mOutEnd;
        if ((end + required) <= MAX_BUFFER_SIZE) {
            expand(end, required);
        } else {
            sourceWrite(buf, 0, end);
            mOutEnd = 0;
        }
    }

    /**
     * @return available space
     */
    private int expand(int end, int amount) {
        int length = end + amount;
        length = length < 0 ? MAX_BUFFER_SIZE
            : Math.min(CoreUtils.roundUpPower2(length), MAX_BUFFER_SIZE);
        mOutBuffer = Arrays.copyOf(mOutBuffer, length);
        return length - end;
    }

    private void sourceWrite(byte[] b, int off, int len) throws IOException {
        try {
            OutputStream out = mSourceOut;
            out.write(b, off, len);
            out.flush();
        } catch (IOException e) {
            throw outputException(e);
        }
    }

    final void tryRecycle() {
        // Not a perfect detection technique, but it should help identify bugs.
        if (mOutEnd != 0) {
            throw new IllegalStateException("Pipe has unflushed output");
        }
        mInRefLookup = null;
        mOutRefMap = null;
    }

    @Override
    // CorePipe subclass must override this method.
    public void recycle() throws IOException {
        close();
    }

    @Override
    public final void close() throws IOException {
        close(null);
    }

    // CorePipe subclass must override this method.
    void close(IOException ex) throws IOException {
        try {
            mSourceOut.close();
        } catch (IOException e) {
            ex = merge(ex, e);
        }

        try {
            mSourceIn.close();
        } catch (IOException e) {
            ex = merge(ex, e);
        }

        if (ex != null) {
            throw ex;
        }
    }

    @Override
    // CorePipe subclass must override this method.
    public boolean isOpen() {
        return true;
    }

    @Override
    public final String toString() {
        return "Pipe@" + Integer.toHexString(System.identityHashCode(this)) +
            "{localAddress=" + localAddress() + ", remoteAddress=" + remoteAddress() + '}';
    }

    private ClosedException noMoreInput() {
        // Throw an exception which is more meaningful than EOFException.
        var e = new ClosedException("Pipe is closed by remote endpoint");
        e.remoteAddress(remoteAddress());
        return e;
    }

    /**
     * Can only be safely called by the reading thread.
     */
    private IOException inputException(IOException ex) throws IOException {
        // Discard the buffer contents to prevent it from being read again.
        mInPos = 0;
        mInEnd = 0;
        close(ex); // always throws the exception
        throw ex;
    }

    private IOException outputException(IOException ex) throws IOException {
        close(ex); // always throws the exception
        throw ex;
    }

    /**
     * Can only be safely called by the reading thread.
     */
    private void closeInput() throws IOException {
        mInPos = 0;
        mInEnd = 0;
        close();
    }

    /**
     * Can only be safely called by the writing thread.
     */
    private void closeOutput() throws IOException {
        try {
            flush();
        } catch (IOException e) {
            close(e); // always throws the exception
        }
        close();
    }

    /**
     * @param e1 can be null
     * @param e2 cannot be null
     * @return e1 with e2 suppressed or else e2 when e1 is null
     */
    static <E extends Throwable> E merge(E e1, E e2) {
        if (e1 == null) {
            return e2;
        } else {
            e1.addSuppressed(e2);
        }
        return e1;
    }

    private final class In extends InputStream implements ObjectInput {
        @Override
        public int read() throws IOException {
            return BufferedPipe.this.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return BufferedPipe.this.read(b, off, len);
        }

        @Override
        public long skip(long n) throws IOException {
            return BufferedPipe.this.skip(n);
        }

        @Override
        public int available() {
            return BufferedPipe.this.available();
        }

        @Override
        public void readFully(byte[] b) throws IOException {
            BufferedPipe.this.readFully(b);
        }

        @Override
        public void readFully(byte[] b, int off, int len) throws IOException {
            BufferedPipe.this.readFully(b, off, len);
        }

        @Override
        public int skipBytes(int n) throws IOException {
            return BufferedPipe.this.skipBytes(n);
        }

        @Override
        public boolean readBoolean() throws IOException {
            return BufferedPipe.this.readBoolean();
        }

        @Override
        public byte readByte() throws IOException {
            return BufferedPipe.this.readByte();
        }

        @Override
        public int readUnsignedByte() throws IOException {
            return BufferedPipe.this.readUnsignedByte();
        }

        @Override
        public short readShort() throws IOException {
            return BufferedPipe.this.readShort();
        }

        @Override
        public int readUnsignedShort() throws IOException {
            return BufferedPipe.this.readUnsignedShort();
        }

        @Override
        public char readChar() throws IOException {
            return BufferedPipe.this.readChar();
        }

        @Override
        public int readInt() throws IOException {
            return BufferedPipe.this.readInt();
        }

        @Override
        public long readLong() throws IOException {
            return BufferedPipe.this.readLong();
        }

        @Override
        public float readFloat() throws IOException {
            return BufferedPipe.this.readFloat();
        }

        @Override
        public double readDouble() throws IOException {
            return BufferedPipe.this.readDouble();
        }

        @Override
        public String readLine() throws IOException {
            return BufferedPipe.this.readLine();
        }

        @Override
        public String readUTF() throws IOException {
            return BufferedPipe.this.readUTF();
        }

        @Override
        public Object readObject() throws IOException {
            return BufferedPipe.this.readObject();
        }

        @Override
        public void close() throws IOException {
            BufferedPipe.this.closeInput();
        }
    }

    private final class Out extends OutputStream implements ObjectOutput {
        @Override
        public void write(int b) throws IOException {
            BufferedPipe.this.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            BufferedPipe.this.write(b, off, len);
        }

        @Override
        public void writeBoolean(boolean v) throws IOException {
            BufferedPipe.this.writeBoolean(v);
        }

        @Override
        public void writeByte(int v) throws IOException {
            BufferedPipe.this.writeByte(v);
        }

        @Override
        public void writeShort(int v) throws IOException {
            BufferedPipe.this.writeShort(v);
        }

        @Override
        public void writeChar(int v) throws IOException {
            BufferedPipe.this.writeChar(v);
        }

        @Override
        public void writeInt(int v) throws IOException {
            BufferedPipe.this.writeInt(v);
        }

        @Override
        public void writeLong(long v) throws IOException {
            BufferedPipe.this.writeLong(v);
        }

        @Override
        public void writeFloat(float v) throws IOException {
            BufferedPipe.this.writeFloat(v);
        }

        @Override
        public void writeDouble(double v) throws IOException {
            BufferedPipe.this.writeDouble(v);
        }

        @Override
        public void writeBytes(String s) throws IOException {
            BufferedPipe.this.writeBytes(s);
        }

        @Override
        public void writeChars(String s) throws IOException {
            BufferedPipe.this.writeChars(s);
        }

        @Override
        public void writeUTF(String s) throws IOException {
            BufferedPipe.this.writeUTF(s);
        }

        @Override
        public void writeObject(Object obj) throws IOException {
            BufferedPipe.this.writeObject(obj);
        }

        @Override
        public void flush() throws IOException {
            BufferedPipe.this.flush();
        }

        @Override
        public void close() throws IOException {
            BufferedPipe.this.closeOutput();
        }
    }
}
