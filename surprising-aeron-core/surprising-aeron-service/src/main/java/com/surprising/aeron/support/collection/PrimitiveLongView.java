package com.surprising.aeron.support.collection;

/** 内部集合边界的只读 long 访问契约，用长度和下标读取避免装箱。它本身不承诺底层内容不可变、线程安全或已经复制，持有期限由实现和调用方约定。 */
public interface PrimitiveLongView {
    int primitiveSize();

    long primitiveValueAt(int index);
}
