"""Reject Android releases whose compiled connection differs from the intended channel."""

import re
import sys
import zipfile


TEST_URL = "https://arm-driver.profstroy-services.ru/"
PROD_URL = TEST_URL + "prod/"
VERSION_FORMATS = {
    "prod": r"\d+\.\d+\.\d+",
    "test3": r"\d+\.\d+\.\d+-test3",
}


def main():
    apk, channel, version, package_id = sys.argv[1:]
    if channel not in VERSION_FORMATS or not re.fullmatch(VERSION_FORMATS[channel], version):
        raise SystemExit("APK: версия манифеста не соответствует контуру")
    expected_package = "ru.profstroyservices.armdriver" + (".test3" if channel == "test3" else "")
    if package_id != expected_package:
        raise SystemExit("APK: идентификатор приложения не соответствует контуру")

    with zipfile.ZipFile(apk) as archive:
        if archive.read("assets/arm-driver-channel").decode("ascii").strip() != expected_package:
            raise SystemExit("APK: маркер контура не соответствует идентификатору приложения")
        dex = [archive.read(name) for name in archive.namelist() if re.fullmatch(r"classes\d*\.dex", name)]

    def contains(value):
        needle = value.encode("utf-8") + b"\0"
        return any(needle in code for code in dex)

    expected_url = PROD_URL if channel == "prod" else TEST_URL
    other_url = TEST_URL if channel == "prod" else PROD_URL
    if not contains(version) or not contains(expected_url):
        raise SystemExit("APK: версия или адрес в скомпилированном коде не соответствуют контуру")
    if contains(other_url):
        raise SystemExit("APK: скомпилированный код содержит адрес другого контура")
    print(f"Проверен контур APK {channel}, версия {version}")


if __name__ == "__main__":
    main()
