package com.github.peterrk.protocache.pc;

public final class Deprecated extends com.github.peterrk.protocache.Message {
	public final static class Valid extends com.github.peterrk.protocache.Message {

		public static final int FIELD_val = 0;

		public Valid() {}
		public Valid(byte[] data) { this(data, 0); }
		public Valid(byte[] data, int offset) { super(data, offset); }

		public int getVal() { return fetchInt32(FIELD_val); }
	}

	public static final int FIELD_child = 7;

	public Deprecated() {}
	public Deprecated(byte[] data) { this(data, 0); }
	public Deprecated(byte[] data, int offset) { super(data, offset); }

	private com.github.peterrk.protocache.pc.Deprecated.Valid _child = null;
	public com.github.peterrk.protocache.pc.Deprecated.Valid getChild() {
		if (_child == null) {
			_child = fetchObject(FIELD_child, new com.github.peterrk.protocache.pc.Deprecated.Valid());
		}
		return _child;
	}

	@Override
	public void init(byte[] data, int offset) {
		_child = null;
		super.init(data, offset);
	}}
