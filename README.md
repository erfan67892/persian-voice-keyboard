# کیبورد صوتی آفلاین فارسی و انگلیسی (TinyASR)

یک کیبورد صوتی (`InputMethodService`) کاملاً آفلاین برای اندروید (`arm64-v8a`) مبتنی بر [dkaraush/tinyasr](https://github.com/dkaraush/tinyasr) و مدل‌های [TelegramMessenger/TinyASR](https://huggingface.co/TelegramMessenger/TinyASR). این برنامه **فقط** مجوز `RECORD_AUDIO` دارد و هیچ مجوز اینترنتی در `AndroidManifest.xml` ندارد.

## ساخت خودکار APK با GitHub Actions
1. فایل ZIP را استخراج کنید و پوشه پروژه را در یک مخزن (Repository) جدید در GitHub آپلود/Push کنید.
2. وارد تب **Actions** در مخزن شوید، روی **Build TinyASR Voice Keyboard APK (arm64-v8a)** بزنید و در صورت نیاز **Run workflow** را انتخاب کنید.
3. پس از پایان ساخت (حدود ۵ تا ۱۰ دقیقه)، فایل `TinyAsrVoiceKeyboard-arm64-v8a` را از بخش **Artifacts** دانلود کرده و APK داخل آن را روی گوشی نصب کنید.

## امضای ثابت APK (برای آپدیت بدون حذف برنامه)
یک‌بار کلید بسازید و آن را جای امنی نگه دارید (در مخزن commit نکنید):

```bash
keytool -genkeypair -v -keystore release.jks -alias tinyasr -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 release.jks > release.jks.base64
```

سپس در GitHub از مسیر **Settings → Secrets and variables → Actions** این چهار مقدار را بسازید: `SIGNING_KEYSTORE_BASE64` (محتوای فایل base64)، `SIGNING_STORE_PASSWORD`، `SIGNING_KEY_ALIAS` (اینجا `tinyasr`) و `SIGNING_KEY_PASSWORD`.

اگر نسخه قبلی با کلید دیگری نصب شده، بار اول باید آن را حذف کنید (مدل‌ها دوباره وارد می‌شوند).

## دانلود و بارگذاری مدل‌ها (`.tzf.gz` و `silero_vad.onnx.gz`)
فایل‌های زیر را از [TelegramMessenger/TinyASR](https://huggingface.co/TelegramMessenger/TinyASR/tree/main/models) دانلود کنید:
- `silero_vad.onnx.gz` (~۱.۸۵ MiB) — **ضروری**
- `fa.tzf.gz` (~۳۴.۱۶ MiB) — مدل اختصاصی فارسی
- `en-fa.tzf.gz` (~۲۸.۷۲ MiB) — مدل دوزبانه انگلیسی + فارسی
- `tinylid.bin.gz` (~۳.۷۰ MiB) — **اختیاری** (برای تشخیص خودکار `EN`/`FA` در حالت `EN+FA`)

**روش ۱ (توصیه‌شده):** برنامه را باز کنید، مجوز میکروفون را بدهید و با دکمه **انتخاب فایل** هر فایل `.gz` (یا نسخه استخراج‌شده آن) را انتخاب کنید؛ برنامه آن را به‌صورت خودکار درون حافظه داخلی استخراج می‌کند.

**روش ۲ (انتقال مستقیم با ADB):**
```bash
adb push silero_vad.onnx.gz /sdcard/Android/data/ir.tinyasr.keyboard/files/models/
adb push fa.tzf.gz /sdcard/Android/data/ir.tinyasr.keyboard/files/models/
adb push en-fa.tzf.gz /sdcard/Android/data/ir.tinyasr.keyboard/files/models/
# اختیاری:
adb push tinylid.bin.gz /sdcard/Android/data/ir.tinyasr.keyboard/files/models/
```
سپس در برنامه دکمه **بررسی پوشه ADB** را بزنید.

## نکات فنی و مجوز
- **نسخه API:** سازگار با `tinyasr.h` نسخه ۱۰ که در هر نشست فقط **یک زبان** (`"fa"` یا `"en"`) می‌پذیرد. در حالت `EN+FA` اگر `tinylid.bin` نصب باشد زبان به‌صورت خودکار تشخیص داده می‌شود و در غیر این صورت می‌توانید با دکمه کنار آن بین `FA` و `EN` جابه‌جا شوید.
- **مجوز:** این پروژه و مدل‌های TinyASR تحت **GPL-3.0-or-later** منتشر شده‌اند؛ Silero VAD تحت **MIT** است. جزئیات کامل در `THIRD_PARTY_NOTICES.md` و `LICENSE` آمده است.
