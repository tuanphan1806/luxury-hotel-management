"""Check the actual text of the three Playwright PDFs, including row boundaries."""
import re
import sys
import unicodedata
from pathlib import Path

from pypdf import PdfReader


def check_one(name, folders):
    files = [path for folder in folders for path in folder.rglob(name)]
    if len(files) != 1:
        raise ValueError(f"Expected one {name}, got {len(files)}")
    pages = []
    for page in PdfReader(files[0]).pages:
        if abs(float(page.mediabox.width) - 595) > 2 or abs(float(page.mediabox.height) - 842) > 2:
            raise ValueError(f"{name} is not A4")
        pages.append(unicodedata.normalize("NFC", re.sub(r"\s+", "", page.extract_text())))
    if not pages or not all(pages) or (name != "long.pdf" and len(pages) != 1):
        raise ValueError(f"Unexpected pagination in {name}")
    text = "".join(pages)
    for marker in ("Tổngcộng", "Thanhtoánròng", "Cảmơn"):
        if text.count(marker) != 1 or marker not in pages[-1]:
            raise ValueError(f"Missing, duplicated or detached closing section in {name} ({marker})")
    if name == "long.pdf":
        for prefix, count in [("ROOM", 20), ("SERVICE", 24), ("NOTE", 24), ("PAYMENT", 24)]:
            for i in range(1, count + 1):
                marker = f"{prefix}{i:03d}"
                if sum(page.count(marker) for page in pages) != 1:
                    raise ValueError(f"Missing, split or duplicated {marker}")
        if text.count("Đãhoànmộtphần") != 12 or "Chuyểnkhoảnngânhàng" not in text:
            raise ValueError("Missing refund details")
        if not all(value in pages[-1] for value in ("2.400.000", "120.000", "2.280.000")):
            raise ValueError("Missing settlement values")
    if name == "group.pdf" and text.count("Đãhoànđủ") != 2:
        raise ValueError("Missing completed refunds in group invoice")
    print(name, "A4", len(pages), "pages, characters", list(map(len, pages)))


if __name__ == "__main__":
    for filename in ("invoice.pdf", "group.pdf", "long.pdf"):
        check_one(filename, [Path(arg) for arg in sys.argv[1:]])
