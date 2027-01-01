// Copyright (c) 2023, Ruan Kunliang.
// Use of this source code is governed by a BSD-style
// license that can be found in the LICENSE file.

package com.github.peterrk.protocache;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Serializes Protobuf messages into the ProtoCache binary format. */
public class ProtoCache {
    /** Creates a serializer utility instance. */
    public ProtoCache() {}

    /**
     * Serializes a Protobuf message into ProtoCache data.
     *
     * @param message initialized Protobuf message
     * @return encoded ProtoCache data
     * @throws NullPointerException if {@code message} is {@code null}
     * @throws IllegalArgumentException if the schema or encoded data exceeds ProtoCache limits
     */
    public static byte[] serialize(Message message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        List<Descriptors.FieldDescriptor> originFields = descriptor.getFields();
        if (descriptor.getOptions().getDeprecated()) {
            throw new IllegalArgumentException("deprecated message: " + descriptor.getFullName());
        }
        int maxId = 1;
        for (Descriptors.FieldDescriptor field : originFields) {
            if (field == null || field.getNumber() <= 0) {
                throw new IllegalArgumentException(String.format("illegal field in %s", descriptor.getFullName()));
            }
            if (maxId < field.getNumber()) {
                maxId = field.getNumber();
            }
        }
        if (maxId > (12 + 25 * 255)) {
            throw new IllegalArgumentException(String.format("too many fields in %s", descriptor.getFullName()));
        }
        if ((maxId - originFields.size()) > 6 && maxId > originFields.size() * 2) {
            throw new IllegalArgumentException(String.format("message %s is too sparse", descriptor.getFullName()));
        }
        Descriptors.FieldDescriptor[] fields = new Descriptors.FieldDescriptor[maxId];
        boolean hasActiveField = false;
        for (Descriptors.FieldDescriptor field : originFields) {
            if (originFields.size() > 1 && hasAliasName(field)) {
                throw new IllegalArgumentException("reserved alias field: " + field.getFullName());
            }
            if (field.getOptions().getDeprecated()) {
                continue;
            }
            hasActiveField = true;
            if (field.isMapField()) {
                validateMapKey(field);
            }
            if (originFields.size() == 1 && hasAliasName(field)) {
                if (!field.isRepeated() || field.getNumber() != 1) {
                    throw new IllegalArgumentException("container alias must be repeated and numbered 1: "
                            + field.getFullName());
                }
                return field.isMapField() ? serializeMap(message, field) : serializeList(message, field);
            }
            int j = field.getNumber() - 1;
            if (fields[j] != null) {
                throw new IllegalArgumentException(String.format("duplicate field id %d in %s", field.getNumber(), descriptor.getFullName()));
            }
            fields[j] = field;
        }
        if (!hasActiveField) {
            throw new IllegalArgumentException("no active fields in " + descriptor.getFullName());
        }
        ArrayList<byte[]> parts = new ArrayList<>(fields.length);
        for (Descriptors.FieldDescriptor field : fields) {
            if (field == null) {
                parts.add(null);
                continue;
            }
            if (field.isRepeated()) {
                if (message.getRepeatedFieldCount(field) == 0) {
                    parts.add(null);
                    continue;
                }
                if (field.isMapField()) {
                    parts.add(serializeMap(message, field));
                } else {
                    parts.add(serializeList(message, field));
                }
            } else {
                if (!message.hasField(field)) {
                    parts.add(null);
                    continue;
                }
                Object value = message.getField(field);
                byte[] unit = serializeField(field, value);
                // A one-word container alias is not necessarily empty.
                if (unit != null && unit.length == 4
                        && field.getType() == Descriptors.FieldDescriptor.Type.MESSAGE
                        && (Data.getInt(unit, 0) == 0 || isEmptyAlias((Message) value))) {
                    unit = null;
                }
                parts.add(unit);
            }
        }
        return packMessage(parts);
    }

    private static byte[] packMessage(ArrayList<byte[]> parts) {
        while (!parts.isEmpty() && parts.get(parts.size() - 1) == null) {
            parts.remove(parts.size() - 1);
        }
        if (parts.isEmpty()) {
            byte[] out = new byte[4];
            Data.putInt(out, 0, 0);
            return out;
        }

        int section = (parts.size() + 12) / 25;
        if (section > 0xff) {
            throw new RuntimeException("too many fields");
        }

        long size = 1 + section * 2;
        int cnt = 0;
        int head = section;
        for (int i = 0; i < Math.min(12, parts.size()); i++) {
            byte[] one = parts.get(i);
            if (one == null) {
                continue;
            }
            if (one.length / 4 < 4) {
                head |= (one.length / 4) << (8 + i * 2);
                size += one.length / 4;
                cnt += one.length / 4;
            } else {
                head |= 1 << (8 + i * 2);
                size += 1 + one.length / 4;
                cnt += 1;
            }
        }
        for (int i = 12; i < parts.size(); i++) {
            byte[] one = parts.get(i);
            if (one == null) {
                continue;
            }
            if (one.length / 4 < 4) {
                size += one.length / 4;
            } else {
                size += 1 + one.length / 4;
            }
        }
        byte[] out = new byte[checkedByteLength(size)];
        Data.putInt(out, 0, head);

        int off = 4;
        for (int i = 12; i < parts.size(); ) {
            int next = Math.min(i + 25, parts.size());
            if (cnt >= (1 << 14)) {
                throw new IllegalArgumentException("message parts overflow");
            }
            long mark = ((long) cnt) << 50;
            for (int j = 0; i < next; j += 2) {
                byte[] one = parts.get(i++);
                if (one == null) {
                    continue;
                }
                if (one.length / 4 < 4) {
                    mark |= ((long) one.length / 4) << j;
                    cnt += one.length / 4;
                } else {
                    mark |= 1L << j;
                    cnt += 1;
                }
            }
            Data.putLong(out, off, mark);
            off += 8;
        }

        int tail = off + cnt * 4;
        for (byte[] one : parts) {
            if (one != null) {
                int width = one.length <= 12 ? one.length : 4;
                tail = writePart(one, out, off, width, tail);
                off += width;
            }
        }
        if (tail != out.length) {
            throw new RuntimeException("size mismatch");
        }
        return out;
    }

    static int checkedByteLength(long words) {
        if (words > Integer.MAX_VALUE / 4) {
            throw new IllegalArgumentException("encoded size exceeds Java byte array limit");
        }
        return (int) words * 4;
    }

    // A part that does not fit inline occupies the next free bytes in the tail.
    private static int writePart(byte[] part, byte[] out, int offset, int width, int tail) {
        if (part.length <= width) {
            System.arraycopy(part, 0, out, offset, part.length);
            return tail;
        }
        Data.putInt(out, offset, (tail - offset) | 3);
        System.arraycopy(part, 0, out, tail, part.length);
        return tail + part.length;
    }

    private static boolean hasAliasName(Descriptors.FieldDescriptor field) {
        return field.getName().equals("_") || field.getName().equals("_x_");
    }

    private static boolean isEmptyAlias(Message message) {
        List<Descriptors.FieldDescriptor> fields = message.getDescriptorForType().getFields();
        if (fields.size() != 1) {
            return false;
        }
        Descriptors.FieldDescriptor field = fields.get(0);
        // Preserve omission of empty aliases without discarding short boolean arrays.
        return field.isRepeated()
                && hasAliasName(field)
                && message.getRepeatedFieldCount(field) == 0;
    }

    private static byte[] serializeScalar(int value) {
        byte[] out = new byte[4];
        Data.putInt(out, 0, value);
        return out;
    }

    private static byte[] serializeScalar(long value) {
        byte[] out = new byte[8];
        Data.putLong(out, 0, value);
        return out;
    }

    private static byte[] serializeScalar(float value) {
        byte[] out = new byte[4];
        Data.putFloat(out, 0, value);
        return out;
    }

    private static byte[] serializeScalar(double value) {
        byte[] out = new byte[8];
        Data.putDouble(out, 0, value);
        return out;
    }

    private static byte[] serializeField(Descriptors.FieldDescriptor field, Object value) {
        switch (field.getType()) {
            case MESSAGE:
                return serialize((Message) value);
            case BYTES:
                return serialize((ByteString) value);
            case STRING:
                return serialize((String) value);
            case DOUBLE:
                return serializeScalar((Double) value);
            case FLOAT:
                return serializeScalar((Float) value);
            case FIXED64:
            case UINT64:
            case SFIXED64:
            case SINT64:
            case INT64:
                return serializeScalar((Long) value);
            case FIXED32:
            case UINT32:
            case SFIXED32:
            case SINT32:
            case INT32:
                return serializeScalar((Integer) value);
            case BOOL:
                return serializeScalar((Boolean) value ? 1 : 0);
            case ENUM:
                return serializeScalar(((Descriptors.EnumValueDescriptor) value).getNumber());
        }
        throw new IllegalArgumentException(String.format("unsupported field: %s", field.getFullName()));
    }

    private static byte[] serialize(String value) {
        return serialize(value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] serialize(ByteString value) {
        int prefix = bytePrefixSize(value.size());
        byte[] out = newByteUnit(value.size(), prefix);
        value.copyTo(out, prefix);
        return out;
    }

    private static byte[] serialize(byte[] value) {
        int prefix = bytePrefixSize(value.length);
        byte[] out = newByteUnit(value.length, prefix);
        System.arraycopy(value, 0, out, prefix, value.length);
        return out;
    }

    private static int bytePrefixSize(int size) {
        if (size >= (1 << 28)) {
            throw new IllegalArgumentException("byte sequence too long");
        }
        // The byte length is shifted left by two and stored as a base-128 varint.
        int bits = Integer.SIZE - Integer.numberOfLeadingZeros((size << 2) | 1);
        return (bits + 6) / 7;
    }

    private static byte[] newByteUnit(int size, int prefix) {
        byte[] out = new byte[(prefix + size + 3) & ~3];
        int mark = size << 2;
        for (int i = 0; i < prefix - 1; i++) {
            out[i] = (byte) (mark | 0x80);
            mark >>>= 7;
        }
        out[prefix - 1] = (byte) mark;
        return out;
    }

    private static byte[] serializeList(Message message, Descriptors.FieldDescriptor field) {
        switch (field.getType()) {
            case MESSAGE:
                return serializeObjectList(message, field, (object) -> serialize((Message) object));
            case BYTES:
                return serializeObjectList(message, field, (object) -> serialize((ByteString) object));
            case STRING:
                return serializeObjectList(message, field, (object) -> serialize((String) object));
            case DOUBLE:
                return serializeScalarList(message, field, 2, (data, offset, value) -> {
                    Data.putDouble(data, offset, (Double) value);
                });
            case FLOAT:
                return serializeScalarList(message, field, 1, (data, offset, value) -> {
                    Data.putFloat(data, offset, (Float) value);
                });
            case FIXED64:
            case UINT64:
            case SFIXED64:
            case SINT64:
            case INT64:
                return serializeScalarList(message, field, 2, (data, offset, value) -> {
                    Data.putLong(data, offset, (Long) value);
                });
            case FIXED32:
            case UINT32:
            case SFIXED32:
            case SINT32:
            case INT32:
                return serializeScalarList(message, field, 1, (data, offset, value) -> {
                    Data.putInt(data, offset, (Integer) value);
                });
            case BOOL:
                List<?> flags = (List<?>) message.getField(field);
                int cnt = flags.size();
                int prefix = bytePrefixSize(cnt);
                byte[] out = newByteUnit(cnt, prefix);
                for (int i = 0; i < cnt; i++) {
                    out[prefix + i] = (Boolean) flags.get(i) ? (byte) 1 : 0;
                }
                return out;
            case ENUM:
                return serializeScalarList(message, field, 1, (data, offset, value) -> {
                    Data.putInt(data, offset, ((Descriptors.EnumValueDescriptor) value).getNumber());
                });
            default:
                throw new IllegalArgumentException(String.format("unsupported field: %s", field.getFullName()));
        }
    }

    private static BestArray detectBestArray(byte[][] parts) {
        long[] sizes = new long[]{0, 0, 0};
        for (byte[] one : parts) {
            sizes[0] += 1;
            sizes[1] += 2;
            sizes[2] += 3;
            if (one.length / 4 <= 1) {
                continue;
            }
            sizes[0] += one.length / 4;
            if (one.length / 4 <= 2) {
                continue;
            }
            sizes[1] += one.length / 4;
            if (one.length / 4 <= 3) {
                continue;
            }
            sizes[2] += one.length / 4;
        }
        int mode = 0;
        for (int i = 1; i < 3; i++) {
            if (sizes[i] < sizes[mode]) {
                mode = i;
            }
        }
        return new BestArray(sizes[mode], mode + 1);
    }

    private static byte[] serializeObjectList(Message message, Descriptors.FieldDescriptor field, Function<Object, byte[]> serializer) {
        List<?> elements = (List<?>) message.getField(field);
        int cnt = elements.size();
        byte[][] parts = new byte[cnt][];
        for (int i = 0; i < cnt; i++) {
            parts[i] = serializer.apply(elements.get(i));
        }
        BestArray ret = detectBestArray(parts);
        byte[] out = new byte[checkedByteLength(1 + ret.size)];
        Data.putInt(out, 0, (parts.length << 2) | ret.width);
        ret.width *= 4;

        int off = 4;
        int tail = off + cnt * ret.width;
        for (byte[] one : parts) {
            tail = writePart(one, out, off, ret.width, tail);
            off += ret.width;
        }
        if (tail != out.length) {
            throw new RuntimeException("size mismatch");
        }
        return out;
    }

    private static byte[] serializeScalarList(Message message, Descriptors.FieldDescriptor field,
                                              int width, IDataFiller filler) {
        int size = message.getRepeatedFieldCount(field);
        if (size >= (1 << 28)) {
            throw new IllegalArgumentException("array size overflow");
        }
        int mark = (size << 2) | width;
        byte[] out = new byte[4 + size * width * 4];
        Data.putInt(out, 0, mark);
        // Protobuf materializes every enum descriptor when asked for the entire list.
        List<?> elements = field.getType() == Descriptors.FieldDescriptor.Type.ENUM
                ? null : (List<?>) message.getField(field);
        int off = 4;
        for (int i = 0; i < size; i++) {
            Object value = elements != null ? elements.get(i) : message.getRepeatedField(field, i);
            filler.fill(out, off, value);
            off += width * 4;
        }
        return out;
    }

    private static void validateMapKey(Descriptors.FieldDescriptor field) {
        Descriptors.FieldDescriptor key = field.getMessageType().getFields().get(0);
        switch (key.getJavaType()) {
            case STRING:
            case INT:
            case LONG:
                return;
            default:
                throw new IllegalArgumentException("unsupported map key type " + key.getType()
                        + " in " + field.getFullName());
        }
    }

    private static byte[] serializeMap(Message message, Descriptors.FieldDescriptor field) {
        List<Descriptors.FieldDescriptor> subfields = field.getMessageType().getFields();
        Descriptors.FieldDescriptor keyField = subfields.get(0);
        Descriptors.FieldDescriptor valueField = subfields.get(1);

        boolean stringKeys = keyField.getType() == Descriptors.FieldDescriptor.Type.STRING;
        int total = message.getRepeatedFieldCount(field);
        byte[][] keys = new byte[total][];
        byte[][] values = new byte[total][];
        for (int i = 0; i < total; i++) {
            Message entry = (Message) message.getRepeatedField(field, i);
            Object key = entry.getField(keyField);
            keys[i] = stringKeys ? ((String) key).getBytes(StandardCharsets.UTF_8) : serializeField(keyField, key);
            values[i] = serializeField(valueField, entry.getField(valueField));
        }

        int[] order = new int[total];
        PerfectHash index = PerfectHash.build(new KeyReader(keys), order);
        if (stringKeys) {
            for (int i = 0; i < total; i++) {
                keys[i] = serialize(keys[i]);
            }
        }
        int indexSize = (index.byteSize + 3) / 4;
        BestArray k = detectBestArray(keys);
        BestArray v = detectBestArray(values);

        byte[] out = new byte[checkedByteLength(indexSize + k.size + v.size)];
        System.arraycopy(index.data, index.offset, out, 0, index.byteSize);
        int mark = Data.getInt(out, 0);
        mark |= (k.width << 30) | (v.width << 28);
        Data.putInt(out, 0, mark);

        k.width *= 4;
        v.width *= 4;

        int off = indexSize * 4;
        int tail = off + total * (k.width + v.width);
        for (int i : order) {
            tail = writePart(keys[i], out, off, k.width, tail);
            off += k.width;
            tail = writePart(values[i], out, off, v.width, tail);
            off += v.width;
        }
        if (tail != out.length) {
            throw new RuntimeException("size mismatch");
        }
        return out;
    }

    private interface IDataFiller {
        void fill(byte[] data, int offset, Object object);
    }

    private static final class BestArray {
        public long size;
        public int width;

        public BestArray(long size, int width) {
            this.size = size;
            this.width = width;
        }
    }

    private static final class KeyReader implements PerfectHash.IKeySource {
        private final byte[][] keys;
        private int position;

        KeyReader(byte[][] keys) {
            this.keys = keys;
        }

        @Override
        public void reset() {
            position = 0;
        }

        @Override
        public int total() {
            return keys.length;
        }

        @Override
        public byte[] next() {
            return keys[position++];
        }
    }
}
