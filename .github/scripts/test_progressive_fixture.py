import os
import tempfile
import unittest
from progressive_fixture import ETAG, reply

class ProgressiveFixtureTest(unittest.TestCase):
    def test_exact_range_and_stable_identity(self):
        with tempfile.TemporaryDirectory() as folder:
            path=os.path.join(folder,"synthetic")
            with open(path,"wb") as target:
                target.write(bytes(range(100)))
            status,body,headers,interval=reply(path,"bytes=20-29")
            self.assertEqual((206,bytes(range(20,30)),(20,29)),(status,body,interval))
            self.assertEqual("bytes 20-29/100",headers["Content-Range"])
            self.assertEqual(ETAG,headers["ETag"])
            self.assertEqual(bytes(range(95,100)),reply(path,"bytes=95-")[1])
            self.assertEqual(bytes(range(100)),reply(path,None)[1])
            for bad in ("bytes=100-","bytes=99-98","bytes=1-2,4-5","bytes=-10","bytes="+"9"*100+"-"):
                self.assertEqual(416,reply(path,bad)[0])

if __name__ == '__main__':
    unittest.main()
