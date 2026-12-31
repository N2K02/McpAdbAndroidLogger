import unittest
import xml.etree.ElementTree as ET
import ui_tour as ui

PKG="dev.n2k02.mcplogger"
LABEL="Save incident reports"
def nodes(xml):return list(ET.fromstring(xml).iter("node"))
def actual(pkg=PKG, checked="true", body="", extra=""):
    return f'<node package="{pkg}" enabled="true" checkable="true" checked="{checked}" bounds="[0,100][900,200]" {extra}>{body}</node>'
def label(pkg=PKG):
    return f'<node package="{pkg}" content-desc="{LABEL}" checkable="false"/>'

class ConsentSwitchTest(unittest.TestCase):
    def test_actual_ancestor_not_virtual_label(self):
        n=ui.consent_switch(nodes(actual(body=label())),PKG,LABEL)
        self.assertEqual(n.get("checked"),"true")
        self.assertEqual(n.get("bounds"),"[0,100][900,200]")
    def test_direct_action_node(self):
        n=ui.consent_switch(nodes(actual(checked="false",extra=f'content-desc="{LABEL}"')),PKG,LABEL)
        self.assertEqual(n.get("checked"),"false")
    def test_adjacent_or_foreign_target_rejected(self):
        self.assertIsNone(ui.consent_switch(nodes("<root>"+label()+actual()+"</root>"),PKG,LABEL))
        self.assertIsNone(ui.consent_switch(nodes(actual(pkg="other",body=label())),PKG,LABEL))
    def test_ambiguous_target_rejected(self):
        x=actual(body=label())
        self.assertIsNone(ui.consent_switch(nodes("<root>"+x+x+"</root>"),PKG,LABEL))
    def test_invalid_bounds_or_disabled(self):
        x=actual(body=label())
        for bad in (x.replace('enabled="true"','enabled="false"'),x.replace('[900,200]','[0,100]')):
            self.assertIsNone(ui.consent_switch(nodes(bad),PKG,LABEL))

if __name__=="__main__":unittest.main()
