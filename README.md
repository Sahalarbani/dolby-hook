# Dolby Hook

Modul LSPosed kecil, pasangan modul Magisk Moto Dolby. Scope hanya dua
proses: `com.dolby.daxservice` dan `com.motorola.dolby.dolbyui`.

- daxService: `registerReceiverAsUser` UserHandle.ALL -> user sekarang
  (izin INTERACT_ACROSS_USERS_FULL signature-only).
- daxService v0.3.0: re-assert enable `setDsOn` di tiga titik (lewati
  guard same-value Helper.setDolbyEnabled, sesudah restartDolbyInstance,
  sesudah dispatchAudioRoutesChanged), jawab query
  `/8/ht_dev_supported` dengan `supported=0`, log diagnostik
  setEnabled + konstruktor DolbyAudioEffect.
- UI: wrapper MotorolaSettings/WavesBlocked/Checkin/SST dijawab aman
  supaya class framework Motorola asing tidak perlu dimuat; telemetri
  checkin mati, SST dilaporkan nonaktif.
