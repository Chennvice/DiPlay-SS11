from pathlib import Path
from shutil import rmtree
from subprocess import run
from struct import pack as struct_pack, pack_into, unpack_from
from sys import argv
from zipfile import ZipFile
import re


ROOT = Path(__file__).resolve().parents[1]
WORK = ROOT / "ss11-adaptation" / "build"
PREFIX = Path("com/shilapi/xcertplay")
RUNTIME = "Lcom/shilapi/xcertplay/media/H52Runtime;"
BT = "Lcom/shilapi/xcertplay/transport/Ss11Bluetooth;"
BT_SETTINGS = "Lcom/shilapi/xcertplay/transport/Ss11BluetoothSettings;"
CONTROLS = "Lcom/shilapi/xcertplay/transport/Ss11Controls;"
VERSION_CODE = 95
VERSION_NAME = "SS11-r15"


def replace_once(value, before, after):
    if value.count(before) != 1:
        raise ValueError(f"Expected one match for {before!r}")
    return value.replace(before, after, 1)


def patch(tree, name, before, after):
    path = WORK / tree / PREFIX / (name + ".smali")
    path.write_text(replace_once(path.read_text(encoding="utf-8"), before, after), encoding="utf-8")


def method_prelude(tree, name, signature, prelude):
    path = WORK / tree / PREFIX / (name + ".smali")
    body = path.read_text(encoding="utf-8")
    frame = re.compile(r"(^\.method [^\n]* " + re.escape(signature)
                       + r"\n(?:(?!^\.end method$).)*?)(^    \.line \d+\n)", re.M | re.S)
    edited, count = frame.subn(lambda m: m[1] + prelude + "\n" + m[2], body)
    if count != 1:
        raise ValueError(f"Missing method: {name}.{signature}")
    path.write_text(edited, encoding="utf-8")


def fallback(register, action, label="ss11_legacy"):
    return (f"    invoke-static {{}}, {RUNTIME}->isSs11()Z\n"
            f"    move-result {register}\n"
            f"    if-eqz {register}, :{label}\n\n"
            + action + f"\n\n    :{label}\n")


def prepare(base_apk, source_archive, java, baksmali):
    for name in ("classes2", "classes5"):
        tree = (WORK / name).resolve()
        if tree.parent != WORK.resolve():
            raise ValueError("Unexpected generated smali directory")
        if tree.exists():
            rmtree(tree)
    WORK.mkdir(parents=True, exist_ok=True)
    with ZipFile(base_apk) as apk:
        dex = WORK / "base-classes2.dex"
        dex.write_bytes(apk.read("classes2.dex"))
    run([java, "-jar", baksmali, "d", "--api", "18", "-j", "4", str(dex),
         "-o", str(WORK / "classes2")], check=True)

    with ZipFile(source_archive) as archive:
        source_prefix = "android_tree/classes5/"
        sources = [name for name in archive.namelist()
                   if name.startswith(source_prefix) and name.endswith(".smali")]
        if not sources:
            raise ValueError("The C7A-R2 archive is missing the classes5 smali tree")
        tree = (WORK / "classes5").resolve()
        for name in sources:
            target = (tree / name[len(source_prefix):]).resolve()
            if not target.is_relative_to(tree):
                raise ValueError("Invalid path in the C7A-R2 archive")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(name))
    path = WORK / "classes5" / PREFIX / "media/H52Runtime.smali"
    with path.open("a", encoding="utf-8") as file:
        file.write("""
.method public static isSs11()Z
    .registers 2

    const-string v0, "g0009h"
    sget-object v1, Landroid/os/Build;->DEVICE:Ljava/lang/String;
    invoke-virtual {v0, v1}, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z
    move-result v0
    if-eqz v0, :done
    const-string v0, "mt6735"
    sget-object v1, Landroid/os/Build;->HARDWARE:Ljava/lang/String;
    invoke-virtual {v0, v1}, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z
    move-result v0
    :done
    return v0
.end method
""")
    method_prelude("classes5", "media/H52Runtime", "capFrameRate(I)I",
                   fallback("v0", "    const/16 v0, 0x1e\n    return v0"))
    method_prelude("classes5", "media/H52Runtime", "applyForcedProfile(Landroid/content/Context;)V",
                   fallback("v0", "    return-void"))
    method_prelude("classes5", "ui/OemHotspot5gGuideDialog", "checkAndPrompt(Landroid/app/Activity;)V",
                   fallback("v0", "    return-void"))
    method_prelude("classes5", "ui/OemQuickSelectDialog", "connectAnwDevice(Landroid/content/Context;Ljava/lang/String;)V",
                   fallback("v0", "    return-void"))
    method_prelude("classes5", "ui/OemQuickSelectDialog",
                   "queryConnectedDevice(Landroid/content/Context;)Lcom/shilapi/xcertplay/ui/OemQuickSelectDialog$BtItem;",
                   fallback("v0", "    const/4 v0, 0x0\n    return-object v0"))
    show_bt = "    :cond_1a\n    nop\n\n    .line 76\n    new-instance v1, Landroid/app/Dialog;"
    patch("classes5", "ui/OemQuickSelectDialog", show_bt,
          "    :cond_1a\n" + fallback("v1", f"    invoke-static {{v0}}, {BT_SETTINGS}->show(Landroid/app/Activity;)V\n    return-void")
          + show_bt.removeprefix("    :cond_1a\n"))
    method_prelude("classes5", "system/VehicleProfile", "badge(Landroid/content/Context;)Ljava/lang/String;",
                   fallback("v0", '    const-string v0, "吉利 SS-11 · MT6735"\n    return-object v0'))
    method_prelude("classes5", "ui/GeelyFirstConnectUi", "hotspotStartupEnabled(Landroid/content/Context;)Z",
                   fallback("v0", "    const/4 v0, 0x0\n    return v0"))

    # Skip the H52-only settings while leaving manual hotspot configuration available.
    start = "    .line 738\n    invoke-static {}, Lcom/shilapi/xcertplay/network/H52Hotspot5gEngine;->isCurrent5g()Z"
    patch("classes5", "ui/Q6Screens", start,
          fallback("v2", """    const v11, -0xedd5e2
    const v15, -0xe090be
    move-object/from16 v16, v9
    const v9, -0xb52180
    goto/16 :ss11_manual_hotspot""") + start)
    patch("classes5", "ui/Q6Screens", "    .line 816\n    const-string v3, \"gear\"",
          "    :ss11_manual_hotspot\n    .line 816\n    const-string v3, \"gear\"")
    settings_start = "    .line 279\n    const-string v0, \"diplay\""
    patch("classes5", "ui/DiPlaySettingsPage", settings_start,
          fallback("v0", "    goto/16 :ss11_locale") + settings_start)
    patch("classes5", "ui/DiPlaySettingsPage", "    .line 295\n    sget-object v0,",
          "    :ss11_locale\n    .line 295\n    sget-object v0,")

    backend = "transport/PlatformBluetoothBackend"
    for signature, method, result in (
        ("localAddress()Ljava/lang/String;", "localAddress", "Ljava/lang/String;"),
        ("pairedDevices()Ljava/util/List;", "pairedDevices", "Ljava/util/List;"),
    ):
        method_prelude("classes5", backend, signature, fallback("v0", f"""    iget-object v0, p0, Lcom/shilapi/xcertplay/transport/PlatformBluetoothBackend;->context:Landroid/content/Context;
    invoke-static {{v0}}, {BT}->{method}(Landroid/content/Context;){result}
    move-result-object v0
    return-object v0"""))
    patch("classes5", backend, "    move-object/from16 v4, p4\n\n    const-string v5, \" elapsedMs=\"",
          "    move-object/from16 v4, p4\n\n" + fallback("v0", f"""    iget-object v0, v1, Lcom/shilapi/xcertplay/transport/PlatformBluetoothBackend;->context:Landroid/content/Context;
    move-object/from16 v5, p3
    invoke-static {{v0, v2, v3, v5, v4}}, {BT}->connect(Landroid/content/Context;Ljava/lang/String;Ljava/util/UUID;Lkotlin/jvm/functions/Function1;Lkotlin/jvm/functions/Function0;)Lcom/shilapi/xcertplay/transport/BlockingDuplexByteStream;
    move-result-object v0
    return-object v0""") + '    const-string v5, " elapsedMs="')

    # Keep the retry UI but give it the actual SS-11 backend's failure message.
    method_prelude("classes2", "DiPlayActivity", "showGeelyPhoneLookupFailure(Ljava/lang/Throwable;)V",
                   fallback("v0", f"""    invoke-static {{p0, p1}}, {BT_SETTINGS}->showIfTransportUnavailable(Landroid/app/Activity;Ljava/lang/Throwable;)Z
    move-result v0
    if-eqz v0, :ss11_legacy
    return-void"""))
    builder_start = "    .line 1426\n    sget v2, Lcom/shilapi/xcertplay/host/R$string;->geely_bt_picker_failed_message:I"
    patch("classes2", "DiPlayActivity", builder_start,
          fallback("v2", f"""    invoke-virtual {{p1}}, Ljava/lang/Throwable;->getLocalizedMessage()Ljava/lang/String;
    move-result-object v2
    if-nez v2, :ss11_message
    const-string v2, "无法读取车机配对列表。可尝试用数据线连接 iPhone。"
    goto :ss11_message""", "ss11_error_gate") + builder_start)
    failure = ("    move-result-object v2\n\n    check-cast v2, Ljava/lang/CharSequence;\n\n"
               "    invoke-virtual {v1, v2}, Landroid/app/AlertDialog$Builder;->setMessage(Ljava/lang/CharSequence;)Landroid/app/AlertDialog$Builder;\n\n"
               "    move-result-object v1\n\n    .line 1427")
    patch("classes2", "DiPlayActivity", failure, failure.replace("    check-cast", "    :ss11_message\n    check-cast", 1))

    scale = """    const-string v2, "display_scale_tenths"

    const/16 v3, 0xa

    invoke-interface {v0, v2, v3}, Landroid/content/SharedPreferences;->getInt(Ljava/lang/String;I)I

    move-result v2"""
    patch("classes2", "AirPlayPersistence", scale, fallback("v3", f"""    invoke-static {{v0}}, {CONTROLS}->displayScale(Landroid/content/SharedPreferences;)I
    move-result v2
    goto :ss11_scale""") + scale + "\n    :ss11_scale")
    patch("classes2", "CarPlayHostActivity",
          "    :cond_13\n    sget-object v0, Lcom/shilapi/xcertplay/AppLocale;->INSTANCE:Lcom/shilapi/xcertplay/AppLocale;",
          f"""    :cond_13
    iget-object v0, p0, Lcom/shilapi/xcertplay/CarPlayHostActivity;->controller:Lcom/shilapi/xcertplay/orchestration/CarPlayController;
    invoke-static {{p0, v0}}, {CONTROLS}->onResume(Landroid/app/Activity;Lcom/shilapi/xcertplay/orchestration/CarPlayController;)V
    sget-object v0, Lcom/shilapi/xcertplay/AppLocale;->INSTANCE:Lcom/shilapi/xcertplay/AppLocale;""")
    patch("classes2", "CarPlayHostActivity",
          "    invoke-super {p0}, Landroidx/activity/ComponentActivity;->onPause()V",
          f"""    invoke-static {{p0}}, {CONTROLS}->onPause(Landroid/app/Activity;)V
    invoke-super {{p0}}, Landroidx/activity/ComponentActivity;->onPause()V""")
    session_field = "    iput-object v0, p0, Lcom/shilapi/xcertplay/ModernSession;->session:Landroid/media/session/MediaSession;"
    patch("classes2", "ModernSession", session_field, session_field + f"""
    invoke-static {{}}, {RUNTIME}->isSs11()Z
    move-result v1
    if-eqz v1, :ss11_session
    const/4 v1, 0x3
    invoke-virtual {{v0, v1}}, Landroid/media/session/MediaSession;->setFlags(I)V
    :ss11_session""")

    reconnect = "    .line 3882\n    :cond_7\n"
    patch("classes2", "CarPlayHostActivity", reconnect,
          reconnect + fallback("v0", f"""    invoke-static {{p1}}, {BT}->isTransportUnavailableMessage(Ljava/lang/String;)Z
    move-result v0
    if-eqz v0, :ss11_legacy
    return-void"""))

    method_prelude("classes2", "CarPlayHostActivity", "recordExplicitFailure(Ljava/lang/String;)V",
                   fallback("v0", f"""    invoke-static {{p0, p1}}, {BT_SETTINGS}->notifyTransportUnavailable(Landroid/app/Activity;Ljava/lang/String;)V"""))

    # The OEM AP selects its channel at runtime, independently of the H52 defaults.
    hotspot_channel = """    invoke-static {v12, v14}, Lcom/shilapi/xcertplay/compat/H52WirelessDiagnostics;->channel(II)I

    move-result v19"""
    patch("classes2", "network/ManualHotspotManager", hotspot_channel,
          fallback("v19", f"""    invoke-static {{v12}}, {BT}->hotspotChannel(I)I
    move-result v19
    goto :ss11_hotspot_channel""") + hotspot_channel + "\n    :ss11_hotspot_channel")

    # Prefer USB on the first launch and honor explicitly saved transport choices.
    patch("classes2", "AirPlayPersistence", """    const-string/jumbo v1, "wireless_enabled"

    const/4 v2, 0x1

    invoke-interface {v0, v1, v2}, Landroid/content/SharedPreferences;->getBoolean(Ljava/lang/String;Z)Z

    move-result v0

    return v0""", """    const-string/jumbo v1, "wireless_enabled"

    const/4 v2, 0x0

    invoke-interface {v0, v1, v2}, Landroid/content/SharedPreferences;->getBoolean(Ljava/lang/String;Z)Z

    move-result v0

    return v0""")

    # The home screen hardcodes connect(true) when no session is alive, which
    # both forces wireless at launch and persists wireless_enabled=true. Read
    # the stored choice instead, so the transport buttons stay authoritative.
    patch("classes2", "DiPlayActivity", """    .line 267
    :cond_31
    invoke-direct {p0, v2}, Lcom/shilapi/xcertplay/DiPlayActivity;->connect(Z)V""",
          """    .line 267
    :cond_31
    sget-object v1, Lcom/shilapi/xcertplay/AirPlayPersistence;->INSTANCE:Lcom/shilapi/xcertplay/AirPlayPersistence;

    move-object v2, p0

    check-cast v2, Landroid/content/Context;

    invoke-virtual {v1, v2}, Lcom/shilapi/xcertplay/AirPlayPersistence;->loadWirelessEnabled(Landroid/content/Context;)Z

    move-result v2

    invoke-direct {p0, v2}, Lcom/shilapi/xcertplay/DiPlayActivity;->connect(Z)V""")


def manifest(data):
    data = bytearray(data)
    offset = 8
    ids = ()
    patched = 0
    while offset < len(data):
        tag, header, size = unpack_from("<HHI", data, offset)
        if size < header or not size:
            raise ValueError("Invalid Android manifest chunk")
        if tag == 0x180:
            ids = unpack_from(f"<{(size - header) // 4}I", data, offset + header)
        if tag == 0x102:
            attr_start, attr_size, attr_count = unpack_from("<HHH", data, offset + header + 8)
            for i in range(attr_count):
                attr = offset + header + attr_start + i * attr_size
                _, name, _, _, _, kind, value = unpack_from("<IIIHBBI", data, attr)
                if name < len(ids) and ids[name] == 0x0101021B:
                    if kind != 0x10 or value != 80:
                        raise ValueError("Unexpected original Android version code")
                    pack_into("<I", data, attr + 16, VERSION_CODE)
                    patched += 1
        offset += size
    if patched != 1:
        raise ValueError("Could not identify versionCode")

    # Replace the base manifest's UTF-16 string pool entry without changing its index.
    pool = 8
    tag, header, size = unpack_from("<HHI", data, pool)
    count, styles, flags, strings_start, _ = unpack_from("<5I", data, pool + 8)
    if tag != 1 or header != 28 or styles or flags & 0x100:
        raise ValueError("Unexpected Android manifest string pool")
    offsets_start = pool + header
    offsets = unpack_from(f"<{count}I", data, offsets_start)
    strings = pool + strings_start
    before = struct_pack("<H", 7) + "v1.6.15\0".encode("utf-16-le")
    matches = [offset for offset in offsets if data[strings + offset:strings + offset + len(before)] == before]
    if len(matches) != 1:
        raise ValueError("Could not identify versionName")
    offset = matches[0]
    after = struct_pack("<H", len(VERSION_NAME)) + (VERSION_NAME + "\0").encode("utf-16-le")
    growth = (len(after) - len(before) + 3) & ~3
    pos = strings + offset
    data[pos:pos + len(before)] = after.ljust(len(before) + growth, b"\0")
    for index, other in enumerate(offsets):
        if other > offset:
            pack_into("<I", data, offsets_start + index * 4, other + growth)
    pack_into("<I", data, pool + 4, size + growth)
    pack_into("<I", data, 4, len(data))
    return data


def pack(base):
    with ZipFile(base) as old, ZipFile(WORK / "unsigned.apk", "w") as new:
        for info in old.infolist():
            name = info.filename
            if name.startswith("assets/offline-mfi/"):
                continue
            if name.startswith("META-INF/") and name.endswith((".MF", ".SF", ".RSA")):
                continue
            if name in ("classes2.dex", "classes5.dex"):
                content = (WORK / name).read_bytes()
            else:
                content = old.read(info)
                if name == "AndroidManifest.xml":
                    content = manifest(content)
                if name == "assets/build_info.txt":
                    content = content.rstrip(b"\r\n") + ("-" + VERSION_NAME + "\n").encode("ascii")
            new.writestr(info, content)


if __name__ == "__main__":
    {"prepare": prepare, "pack": pack}[argv[1]](*argv[2:])
