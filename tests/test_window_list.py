"""Compile the launcher's platform-independent query and focus helpers on the host."""
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET


MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
SOURCE = MAIN / 'java/com/anlandnext/MainActivity.java'


class WindowListTest(unittest.TestCase):
    def test_search_and_focus(self):
        source = SOURCE.read_text()
        body = 'import java.util.*;\n' + source[source.index('final class WindowQuery {'):] + '''
class Probe {
    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        assert WindowQuery.matches(102, "IDE 编辑器", WindowQuery.normalize("  ide   "));
        assert WindowQuery.matches(102, "IDE 编辑器", WindowQuery.normalize("编辑"));
        assert WindowQuery.matches(102, "", "02");
        assert !WindowQuery.matches(102, "#10", "#10");
        assert WindowQuery.matches(102, "", "#102");
        assert !WindowQuery.matches(102, "", "#103");
        assert WindowQuery.matches(Long.MAX_VALUE, "", "#9223372036854775807");
        assert WindowQuery.matches(0, "", WindowQuery.normalize("  "));
        List<String> visible = List.of("first", "last");
        assert WindowQuery.neighbor(visible, 0).equals("first");
        assert WindowQuery.neighbor(visible, 1).equals("last");
        assert WindowQuery.neighbor(visible, 2).equals("last");
        assert WindowQuery.neighbor(List.of(), 0) == null;
    }
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / 'Probe.java'
            src.write_text(body)
            subprocess.run(['javac', '-encoding', 'UTF-8', str(src)], check=True)
            subprocess.run(['java', '-ea', '-cp', tmp, 'Probe'], check=True)

    def test_translations(self):
        def formats(directory):
            resources = ET.parse(MAIN / 'res' / directory / 'window_list.xml')
            return {s.get('name'): sorted(re.findall(r'%\d+\$[ds]', s.text))
                    for s in resources.iter('string')}
        default = formats('values')
        self.assertEqual(default, formats('values-zh'))
        self.assertEqual(set(default), set(re.findall(r'R\.string\.(window_(?:list|search)_\w+)', SOURCE.read_text())))


if __name__ == '__main__':
    unittest.main()
