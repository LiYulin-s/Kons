package uk.yurin.kons.dbus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.Container;
import org.freedesktop.dbus.FileDescriptor;
import org.freedesktop.dbus.exceptions.DBusException;
import org.freedesktop.dbus.messages.Message;
import org.freedesktop.dbus.messages.MethodCall;
import org.freedesktop.dbus.messages.MethodReturn;
import org.freedesktop.dbus.messages.constants.ArgumentType;
import org.freedesktop.dbus.messages.constants.HeaderField;
import org.freedesktop.dbus.messages.constants.MessageTypes;
import org.freedesktop.dbus.types.UInt32;
import org.freedesktop.dbus.types.Variant;

/**
 * dbus-java 5.2.2 counts only top-level method FDs and omits generic signal FD headers.
 * Its protected builders let us supply the correct count before serialization; the published
 * library still owns body encoding and SCM_RIGHTS. Java forwards the existing vararg arrays
 * without Kotlin spread copies. No library sources or private implementation state are patched.
 */
final class DescriptorMessages {
    private DescriptorMessages() { }

    static MethodCall call(byte endian, String destination, String path, String iface, String member,
                           byte flags, String signature, Object[] args) throws DBusException {
        return new Call(endian, destination, path, iface, member, flags, signature, args);
    }

    static MethodReturn reply(MethodCall call, String signature, Object[] args) throws DBusException {
        return new Reply(call, signature, args);
    }

    static Message signal(byte endian, String destination, String path, String iface, String member,
                          String signature, Object[] args) throws DBusException {
        return new Signal(endian, destination, path, iface, member, signature, args);
    }

    private static long count(Object value) {
        if (value instanceof FileDescriptor) return 1;
        if (value instanceof Variant<?> variant) return count(variant.getValue());
        if (value instanceof Container container) return count(container.getParameters());
        long count = 0;
        if (value instanceof Object[] array) {
            for (Object item : array) count += count(item);
        } else if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) count += count(entry.getKey()) + count(entry.getValue());
        } else if (value instanceof Iterable<?> sequence) {
            for (Object item : sequence) count += count(item);
        }
        return count;
    }

    private static int descriptorHeader(List<Object> headers) {
        for (int index = 0; index < headers.size(); index++) {
            Object[] field = (Object[]) headers.get(index);
            if (((Number) field[0]).byteValue() == HeaderField.UNIX_FDS) return index;
        }
        return -1;
    }

    private static boolean needsCount(List<Object> headers, int index, long count) {
        if (count == 0) return false;
        if (index < 0) return true;
        Object[] field = (Object[]) headers.get(index);
        Object[] variant = (Object[]) field[1];
        return ((UInt32) variant[1]).longValue() != count;
    }

    private static final class Call extends MethodCall {
        Call(byte endian, String destination, String path, String iface, String member,
             byte flags, String signature, Object[] args) throws DBusException {
            super(endian, destination, path, iface, member, flags, signature, args);
        }

        @Override
        protected void padAndMarshall(List<Object> headers, long serial, String signature, Object... args) throws DBusException {
            long count = count(args);
            if (count != 0) {
                int index = descriptorHeader(headers);
                if (needsCount(headers, index, count)) {
                    Object[] header = createHeaderArgs(HeaderField.UNIX_FDS, ArgumentType.UINT32_STRING, new UInt32(count));
                    if (index < 0) headers.add(header); else headers.set(index, header);
                }
            }
            super.padAndMarshall(headers, serial, signature, args);
        }
    }

    private static final class Reply extends MethodReturn {
        Reply(MethodCall call, String signature, Object[] args) throws DBusException {
            super(call, signature, args);
        }

        @Override
        protected void padAndMarshall(List<Object> headers, long serial, String signature, Object... args) throws DBusException {
            long count = count(args);
            if (count != 0) {
                int index = descriptorHeader(headers);
                if (needsCount(headers, index, count)) {
                    Object[] header = createHeaderArgs(HeaderField.UNIX_FDS, ArgumentType.UINT32_STRING, new UInt32(count));
                    if (index < 0) headers.add(header); else headers.set(index, header);
                }
            }
            super.padAndMarshall(headers, serial, signature, args);
        }
    }

    private static final class Signal extends Message {
        Signal(byte endian, String destination, String path, String iface, String member,
               String signature, Object[] args) throws DBusException {
            super(endian, MessageTypes.SIGNAL.getId(), (byte) 0);
            List<Object> headers = new ArrayList<>(6);
            headers.add(createHeaderArgs(HeaderField.PATH, ArgumentType.OBJECT_PATH_STRING, path));
            headers.add(createHeaderArgs(HeaderField.INTERFACE, ArgumentType.STRING_STRING, iface));
            headers.add(createHeaderArgs(HeaderField.MEMBER, ArgumentType.STRING_STRING, member));
            if (destination != null) headers.add(createHeaderArgs(HeaderField.DESTINATION, ArgumentType.STRING_STRING, destination));
            if (signature != null) headers.add(createHeaderArgs(HeaderField.SIGNATURE, ArgumentType.SIGNATURE_STRING, signature));
            long count = count(args);
            if (count != 0) headers.add(createHeaderArgs(HeaderField.UNIX_FDS, ArgumentType.UINT32_STRING, new UInt32(count)));
            setArgs(args);
            padAndMarshall(headers, getSerial(), signature, args);
        }
    }
}
