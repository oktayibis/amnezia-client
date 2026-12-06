# Google Play yayın rehberi (Android + Android TV)

Uygulama tek bir Play kaydı altında yayınlanır: `com.oktayibis.awgconnect`. Telefon/tablet ve Android TV aynı paket adını kullanır; TV paketinin `versionCode`'u telefonunkinden 1 fazladır (bkz. [RELEASING.md](RELEASING.md)).

Kod tarafındaki Play gereksinimleri karşılanıyor (Aralık 2026):

| Gereksinim | Durum |
|---|---|
| Hedef API: telefon 36, TV 35 (TV için alt sınır 34) | Hazır |
| 16 KB sayfa boyutu (Play, 1 Şubat 2027'den itibaren zorunlu tutuyor) | Hazır: tüm arm64/x86_64 `.so` dosyaları 16 KB hizalı |
| 64 bit + 32 bit ABI'ler, AAB | Hazır |
| VpnService: tünel uygulamanın asıl işlevi, trafik şifreli, kişisel veri toplanmıyor | Hazır |
| Kullanıcı verisi: crash raporları isteğe bağlı, varsayılan kapalı, ilk açılışta soruluyor | Hazır |
| Güncellemeler yalnızca Play üzerinden (Play kurulumunda GitHub'a yönlendirme yok) | Hazır |
| TV: leanback, banner, 160 px ikon, dokunmatik zorunlu değil, D-pad ile tam kullanım | Hazır |
| Yedekleme ve cihazlar arası aktarım anahtarları dışarı çıkarmıyor | Hazır |

## 1. Hesap ve uygulama

1. Kimlik doğrulamasını tamamlayın (Play Console → Hesap ayrıntıları). Android geliştirici doğrulaması 2027'de dünya genelinde zorunlu hale geliyor. GitHub'dan dağıtılan APK'ları imzalayan upload anahtarını da pakete kaydedin.
2. Uygulamayı oluşturun: ad **AWG Connect**, tür Uygulama, ücretsiz.
3. **Play App Signing**'i açın. İlk AAB'yi Console'dan elle yükleyin: API ilk sürümü oluşturamaz. `android-store-bundles` artifact'inde `AWGConnect-<sürüm>-android.aab` dosyasını kullanın.
4. Android TV: Setup → Advanced settings → Form factors → **Android TV**'yi ekleyin. Sonra TV AAB'sini `tv:` kanalına yükleyin.

## 2. Kapalı test (yeni kişisel hesaplar için zorunlu)

Production erişimi için en az **12 test kullanıcısının 14 gün kesintisiz** kapalı testte kalması gerekir. Internal test bu süreye sayılmaz.

1. Testing → Closed testing → kanal oluşturun (API adı `alpha`). Test kullanıcılarını e-posta listesi veya Google Grubu ile ekleyin.
2. GitHub → Settings → Variables → `PLAY_TRACK` = `alpha`. Sonraki tag'ler telefon AAB'sini `alpha` kanalına yükler (varsayılan `internal`). TV AAB'si `tv:internal`'da kalır: Play TV için hazır kapalı test kanalı açmaz ve kapalı test şartını telefon kanalı karşılar. TV'yi de kapalı teste almak isterseniz Console'da TV kapalı test kanalı açıp `PLAY_TV_TRACK` değişkenine adını verin.
3. 14 gün dolunca Dashboard → **Apply for production**. İnceleme genellikle 7 gün kadar sürer.

## 3. Doldurulacak formlar ve önerilen cevaplar

**App access** → "All or some functionality is restricted". İnceleme süresince açık tutacağınız bir test sunucusu için talimat verin:

> The app is a client for the user's own AmneziaWG/WireGuard server; there is no account. To test: open Add server → Text / URL, paste the vpn:// key below, tap Import, then tap the power button and accept the Android VPN dialog. On Android TV: Servers → Send from phone, scan the QR with a phone on the same Wi-Fi, paste the same key, tap Send.
> `vpn://…` (uzun ömürlü test anahtarı — repoya veya public issue'lara koymayın)

**Ads** → No.

**Content rating (IARC)** → Kategori: Utility/Productivity. Şiddet, kullanıcı etkileşimi, konum paylaşımı, satın alma yok. Beklenen sonuç: Everyone / PEGI 3.

**Target audience** → 18+. Böylece Families politikası yükümlülükleri doğmaz.

**Government apps / Financial features / Health / News** → No.

**Data safety**:
- Veri toplanıyor mu: **Yes** (yalnızca isteğe bağlı crash raporları).
- App info and performance → **Crash logs**, **Diagnostics**: toplanıyor, paylaşılmıyor, **isteğe bağlı**, amaç *App functionality / Analytics*.
- Device or other IDs: Firebase kurulum kimliği → toplanıyor, isteğe bağlı, aynı amaç.
- Aktarımda şifreli: Yes. Silme talebi: GitHub issue üzerinden.
- VPN trafiği, DNS, sunucu yapılandırmaları, SSH bilgileri: geliştiriciye hiç gitmiyor, **toplanmıyor**.
- Kamera görüntüleri: cihaz üzerinde işleniyor (ML Kit bundled), toplanmıyor.

**VpnService declaration** (Policy → App content):
- Core functionality: **VPN**.
- Açıklama: "AWG Connect is an open-source AmneziaWG/WireGuard-protocol client. It uses VpnService only to create an encrypted tunnel from the device to a server the user owns or was given. The developer operates no servers, does not see user traffic, and does not redirect or monetize traffic."
- 90 saniyeyi geçmeyen demo videosu: config içe aktarma → Android VPN izin diyaloğu → anahtar simgesi → bağlantı kontrolü.

**Foreground service** → Beyan gerekmiyor: uygulama FGS izni istemiyor, tüneli sistem `VpnService` olarak bağlıyor.

**Privacy policy URL** → `https://github.com/oktayibis/amnezia-client/blob/main/PRIVACY.md`. Politikaya bir iletişim e-postası eklemeniz önerilir: Kullanıcı Verileri politikası bir iletişim noktası bekliyor.

## 4. Mağaza sayfası

- **Kısa açıklama:** "Open-source client for your own AmneziaWG and WireGuard® servers."
- **Uzun açıklama:**
  - Uygulamanın `VpnService` kullandığını ve kullanıcının kendi sunucusunu gerektirdiğini açıkça yazın.
  - Android TV desteğinden bahsedin.
  - "WireGuard" adının ürün adında geçmemesine dikkat edin ve şu ibareyi ekleyin: "WireGuard is a registered trademark of Jason A. Donenfeld." Amnezia/AmneziaWG yalnızca protokol adı olarak geçmeli.
- **Ekran görüntüleri:** telefon (en az 2), 7" ve 10" tablet, Android TV (1920×1080).
- **Görseller:** 512×512 ikon, 1024×500 feature graphic, TV banner 1280×720.

## 5. Her sürümden önce

- `v<major>.<minor>.<patch>` tag'i atın. Pipeline AAB'leri imzalar ve `PLAY_TRACK` (telefon) ile `PLAY_TV_TRACK` (TV) kanallarına yükler.
- App bundle explorer'da "16 KB: supported" ve hedef API'yi kontrol edin.
- Pre-launch report'taki çökme ve erişilebilirlik uyarılarına bakın.
