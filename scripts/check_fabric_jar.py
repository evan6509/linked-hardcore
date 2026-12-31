#!/usr/bin/env python3
"""Installable artifact contract: check a built JAR, including its bundled proxy mod."""
import argparse
import json
from pathlib import Path
import unittest
from zipfile import ZipFile
from io import BytesIO
from typing import NamedTuple


class Target(NamedTuple):
    minecraft: str
    api: str
    loader: str
    proxy: str
    proxy_minecraft: str


TARGETS = {
    '26.2': Target('~26.2', '0.156.0+26.2', '0.19.3', '2.12.0', '>=26.1'),
    '26.3': Target('~26.3', '0.165.0+26.3', '0.19.3', '2.12.0', '>=26.1'),
    '26.4': Target('26.4', '0.169.4+26.4', '0.20.1', '2.13.0', '>=26.4'),
    '26.4.1': Target('26.4.1', '0.170.1+26.4.1', '0.20.1', '2.13.0', '>=26.4'),
}

parser = argparse.ArgumentParser()
parser.add_argument('--target', choices=TARGETS, required=True)
parser.add_argument('--version')
parser.add_argument('--velocity', type=Path)
parser.add_argument('jar', type=Path)
args = parser.parse_args()
target = TARGETS[args.target]


class InstallableJarTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jar = ZipFile(args.jar)
        cls.metadata = json.loads(cls.jar.read('fabric.mod.json'))

    @classmethod
    def tearDownClass(cls):
        cls.jar.close()

    def test_minecraft_is_limited_to_built_target(self):
        self.assertEqual(self.metadata['depends']['minecraft'], target.minecraft)

    def test_target_api_minimum(self):
        self.assertEqual(self.metadata['depends']['fabric-api'], '>=' + target.api)

    def test_loader_and_java_minimum(self):
        self.assertEqual(self.metadata['depends']['fabricloader'], '>=' + target.loader)
        self.assertEqual(self.metadata['depends']['java'], '>=25')

    def test_server_entrypoint_is_present(self):
        self.assertEqual(self.metadata['id'], 'linkedhardcore')
        self.assertEqual(self.metadata['environment'], 'server')
        self.assertTrue(self.metadata['entrypoints']['server'])
        self.assertIn('dev/linkedhardcore/common/CheckpointJson.class', self.jar.namelist())
        for entrypoint in self.metadata['entrypoints']['server']:
            self.assertIn(entrypoint.replace('.', '/') + '.class', self.jar.namelist())
        if args.version:
            self.assertEqual(self.metadata['version'], args.version)

    @unittest.skipUnless(args.velocity, 'No Velocity JAR supplied')
    def test_matching_velocity_plugin(self):
        with ZipFile(args.velocity) as plugin:
            metadata = json.loads(plugin.read('velocity-plugin.json'))
            self.assertEqual(metadata['id'], 'linkedhardcore')
            self.assertIn('dev/linkedhardcore/common/CheckpointJson.class', plugin.namelist())
            self.assertEqual(metadata['version'], self.metadata['version'])
            self.assertIn(metadata['main'].replace('.', '/') + '.class', plugin.namelist())

    def test_bundled_forwarder_is_installable(self):
        nested = self.metadata['jars']
        self.assertEqual(len(nested), 1)
        with ZipFile(BytesIO(self.jar.read(nested[0]['file']))) as proxy:
            metadata = json.loads(proxy.read('fabric.mod.json'))
        self.assertEqual(metadata['id'], 'fabricproxy-lite')
        self.assertEqual(metadata['version'], target.proxy)
        self.assertEqual(metadata['depends']['minecraft'], target.proxy_minecraft)


if __name__ == '__main__':
    unittest.main(argv=[__file__])
