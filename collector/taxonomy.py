"""Generate Android resources from the shared vocabulary."""

from xml.etree import ElementTree as ET
import yaml
from .pipeline import ROOT


def generate():
    data = yaml.safe_load((ROOT / "config/taxonomy.yaml").read_text())
    root = ET.Element("resources")
    for group, items in data.items():
        for suffix, values in [("_ids", items.keys()), ("_labels", items.values())]:
            array = ET.SubElement(root, "string-array", name=group + suffix)
            for value in values:
                ET.SubElement(array, "item").text = value
    ET.indent(root)
    ET.ElementTree(root).write(
        ROOT / "android/app/src/main/res/values/taxonomy.xml", encoding="utf-8"
    )


if __name__ == "__main__":
    generate()
