import unittest

import main

VMS = [
    {"vmid": 9001, "name": "tpl-target", "status": "stopped", "template": 1, "uptime": 0},
    {"vmid": 105, "name": "Red-Fox-Pivot-tpl-target", "status": "running", "uptime": 60},
    {"vmid": 106, "name": "Red-Fox-Pivot-tpl-bastion", "status": "stopped", "uptime": 0},
    {"vmid": 130, "name": "staff-workstation", "status": "stopped", "uptime": 0},
]
CONFIGS = {
    105: {"description": "Pivot for Red Fox\namaterasu-copy: lt1"},
    106: {"description": "Pivot for Red Fox\namaterasu-copy: lt1\n"},
    130: {"description": "my own VM"},
    9001: {"description": "amaterasu-copy: not really"},
}


class QuickDeleteTargets(unittest.TestCase):
    def test_lab_copies_are_the_marked_clones_and_never_templates(self):
        targets, refused = main.quick_delete_targets(VMS, CONFIGS, lab_copies=True)
        self.assertEqual([vm["vmid"] for vm in targets], [105, 106])
        self.assertEqual(refused, [])

    def test_explicit_ids_refuse_templates_and_unknown_ids(self):
        targets, refused = main.quick_delete_targets(VMS, CONFIGS, ids=[130, 9001, 999])
        self.assertEqual([vm["vmid"] for vm in targets], [130])
        self.assertEqual(refused, [(9001, "a template"), (999, "no such VM")])

    def test_nothing_is_chosen_without_ids_or_lab_copies(self):
        self.assertEqual(main.quick_delete_targets(VMS, CONFIGS), ([], []))

    def test_ids_parse_from_commas_or_spaces(self):
        self.assertEqual(main.parse_ids("105,106 107"), [105, 106, 107])


if __name__ == "__main__":
    unittest.main()
