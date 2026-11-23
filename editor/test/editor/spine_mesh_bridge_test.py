# Copyright 2020-2026 The Defold Foundation
# Copyright 2014-2020 King
# Copyright 2009-2014 Ragnar Svensson, Christian Murray
# Licensed under the Defold License version 1.0 (the "License"); you may not use
# this file except in compliance with the License.
#
# You may obtain a copy of the License, together with FAQs at
# https://www.defold.com/license
#
# Unless required by applicable law or agreed to in writing, software distributed
# under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
# CONDITIONS OF ANY KIND, either express or implied. See the License for the
# specific language governing permissions and limitations under the License.

"""Real bridge regression. Run with the spine-smart-mesh virtual environment."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

import numpy as np
from PIL import Image, ImageDraw


class MeshBridgeTests(unittest.TestCase):
    # Attachment-local trace output must not depend on skeleton inheritance,
    # reflected parent scales, or even a singular world transform.
    def test_trace_inheritance_and_local_transform(self):
        tool = Path(os.environ['DEFOLD_SPINE_SMART_MESH'])
        sys.path.insert(0, str(tool))
        import mesh
        resources = Path(__file__).resolve().parents[2] / 'resources'
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for name in ('spine-smart-mesh-bridge.py', 'spine-mesh-trace.py'):
                shutil.copyfile(resources / name, root / name)
            image = Image.new('RGBA', (64, 48))
            ImageDraw.Draw(image).rounded_rectangle((8, 4, 55, 43), radius=6, fill='white')
            image.save(root / 'part.png')
            attachment = {'width': 128, 'height': 96, 'x': 17, 'y': -9,
                          'rotation': 37, 'scaleX': -0.7, 'scaleY': 1.3, 'path': 'part'}
            baseline = None
            for inherit in ('normal', 'onlyTranslation', 'noRotationOrReflection', 'noScale', 'noScaleOrReflection'):
                with self.subTest(inherit=inherit):
                    source = {'skeleton': {'spine': '4.2.43'},
                              'bones': [{'name': 'root', 'scaleX': 0},
                                        {'name': 'part', 'parent': 'root', 'inherit': inherit, 'transform': inherit}],
                              'slots': [{'name': 'slot', 'bone': 'part', 'attachment': 'part'}],
                              'skins': [{'name': 'default', 'attachments': {'slot': {'part': attachment}}}]}
                    request = {'operation': 'mesh', 'trace': True, 'source': source, 'root': str(root),
                               'key': ['default', 'slot', 'part'], 'config': {'detail': 20, 'alpha': 8}}
                    (root / 'request.json').write_text(json.dumps(request))
                    subprocess.run([sys.executable, str(root / 'spine-smart-mesh-bridge.py'), str(tool),
                                    str(root / 'request.json'), str(root / 'result.json')], check=True,
                                   capture_output=True, text=True, timeout=30)
                    result = json.loads((root / 'result.json').read_text())
                    generated = result['attachment']
                    uv = np.asarray(generated['uvs']).reshape(-1, 2)
                    local = np.c_[uv[:, 0] * 128 - 64, 48 - uv[:, 1] * 96, np.ones(len(uv))]
                    expected = (mesh.transform(attachment) @ local.T).T[:, :2]
                    np.testing.assert_allclose(np.asarray(generated['vertices']).reshape(-1, 2), expected, atol=1e-8)
                    if baseline is None:
                        baseline = generated
                    self.assertEqual(baseline, generated)


if __name__ == '__main__':
    unittest.main()
