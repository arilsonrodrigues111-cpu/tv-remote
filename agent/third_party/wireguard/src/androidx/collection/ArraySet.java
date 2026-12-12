package androidx.collection;
public class ArraySet<E> extends java.util.LinkedHashSet<E> { public ArraySet(){super();} public ArraySet(int n){super(Math.max(n,1));} public ArraySet(java.util.Collection<? extends E> c){super(c);} }
