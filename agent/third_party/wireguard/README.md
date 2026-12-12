# WireGuard Android tunnel (Apache-2.0)

Fonte: `com.wireguard.android:tunnel:1.0.20260102` (Maven Central, sources + `jni/*/libwg-go.so` do .aar).
Copyright © 2017-2025 WireGuard LLC. Licença Apache-2.0 (cabeçalho em cada arquivo).

Ajustes para compilar com `javac -source 8` + `dalvik-exchange` (sem Gradle/D8):
- lambdas e method references trocados por código comum (Peer.java, Interface.java);
- `record PeerStats` virou classe normal (Statistics.java);
- `NonNullForAll` sem javax.annotation; `androidx.annotation`/`androidx.collection.ArraySet` com stubs mínimos;
- `newIncompleteFuture()` (API 31) trocado por `new CompletableFuture<>()`.
