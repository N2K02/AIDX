"""Every sound format of AIDX's own decoder against the ffmpeg program, sample by sample, then with damaged packets."""
import os, re, struct, subprocess, sys, tempfile, numpy as np
cli = sys.argv[1]; bad = 0
def ff(*a, **k): return subprocess.run(['ffmpeg', '-v', 'error', '-y', *a], check=True, capture_output=True, **k).stdout
CASES = [('ac3', 'ac3', '5.1', 48000, ['-b:a', '448k'], 'ac3'), ('ac3', 'ac3', 'stereo', 44100, ['-b:a', '192k'], 'ac3'), ('eac3', 'eac3', '5.1', 48000, ['-b:a', '384k'], 'eac3'),
         ('dca', 'dca', '5.1(side)', 48000, ['-strict', '-2', '-b:a', '1411k'], 'dts'), ('truehd', 'truehd', '5.1', 48000, ['-strict', '-2'], 'truehd'),
         ('truehd', 'truehd', 'stereo', 96000, ['-strict', '-2'], 'truehd'), ('mp2', 'mp2', 'stereo', 48000, ['-b:a', '256k'], 'mp2'), ('alac', 'alac', 'stereo', 44100, [], 'mov'),
         ('aac', 'aac', 'stereo', 44100, ['-b:a', '160k'], 'aac'), ('aac', 'aac', '5.1', 48000, ['-b:a', '384k'], 'aac'), ('mp3float', 'libmp3lame', 'stereo', 44100, ['-b:a', '192k'], 'mp3'), ('flac', 'flac', 'stereo', 48000, [], 'flac')]
with tempfile.TemporaryDirectory() as t:
    for codec, enc, layout, rate, extra, box in CASES:
        n = {'stereo': 2}.get(layout, 6); f = f'{t}/x.mka' if box != 'mov' else f'{t}/x.mov'
        src = '|'.join(f'0.3*sin(2*PI*{180 + 130 * c}*t)*(0.6+0.4*sin({c + 2}*t))+0.05*random({c})' for c in range(n))
        ff('-f', 'lavfi', '-i', f'aevalsrc=exprs={src}:s={rate}:c={layout}:d=4', '-c:a', enc, *extra, f)
        # Packets with their lengths, exactly as a player receives them.
        info = subprocess.run(['ffprobe', '-v', 'error', '-show_packets', '-show_data', '-show_streams', '-of', 'default', f], check=True, capture_output=True, text=True).stdout
        hexes = lambda block: bytes.fromhex(''.join(l.split(':', 1)[1][:40].replace(' ', '') for l in block.splitlines() if re.match(r'^[0-9a-f]{8}: ', l)))
        with open(f'{t}/p', 'wb') as o:
            for b in re.findall(r'\[PACKET\](.*?)\[/PACKET\]', info, re.S): d = hexes(b.split('data=', 1)[1]); o.write(struct.pack('<I', len(d)) + d)
        if codec == 'truehd':  # players hand over 16 small packets at once
            raw = open(f'{t}/p', 'rb').read(); at = 0; list_ = []
            while at < len(raw): k = struct.unpack_from('<I', raw, at)[0]; list_.append(raw[at + 4:at + 4 + k]); at += 4 + k
            joined = [b''.join(list_[i:i + 16]) for i in range(0, len(list_), 16)]; open(f'{t}/p', 'wb').write(b''.join(struct.pack('<I', len(j)) + j for j in joined))
        config = re.search(r'\[STREAM\](.*?)\[/STREAM\]', info, re.S).group(1); config = hexes(config.split('extradata=', 1)[1]) if codec in ('alac', 'aac', 'flac') else b''
        open(f'{t}/c', 'wb').write(config)
        said = subprocess.run([cli, codec, f'{t}/p', f'{t}/o', f'{t}/c'], check=True, capture_output=True, text=True).stdout.strip()
        ours = np.fromfile(f'{t}/o', '<i2').astype(int)
        # The reference keeps the start that players cut off, and rounds without added noise.
        ref = np.frombuffer(ff('-flags2', '+skip_manual', '-i', f, '-f', 'f32le', '-c:a', 'pcm_f32le', '-'), '<f4')
        ref = np.clip(np.rint(ref * 32768), -32768, 32767).astype(int); m = min(len(ours), len(ref)); far = np.abs(ours[:m] - ref[:m]).max() if m else 99
        ok = m > 0 and abs(len(ours) - len(ref)) <= n * 2 and far <= 1 and f'channels {n}' in said and f'rate {rate}' in said and 'damaged 0' in said; bad += not ok
        print('ok  ' if ok else 'FAIL', codec, layout, rate, said, 'reference', len(ref), 'largest difference', far)
        for seed in range(1, 1 + int(os.environ.get('SEEDS', 25))):
            r = subprocess.run([cli, codec, f'{t}/p', f'{t}/o', f'{t}/c', str(seed)], capture_output=True, text=True, timeout=60)
            if r.returncode: bad += 1; print('FAIL damaged', codec, seed, r.stderr[-600:]); break
print('sound', 'FAILED' if bad else 'passed'); sys.exit(bool(bad))
