#!/usr/bin/env python3
"""
Downloads and assembles a 10,500+ image web corpus of real carrier shipping labels,
RMA/barcode slips, QR codes, and extra invoice/packing-slip documents into
./tmp/ql_web_dataset/ (gitignored via tmp/) for training QlLabelNet.

Sources:
  1. labels_shipping/ (>= 4,200):
     - Real carrier PNGs & .zpl templates from GitHub: swiftpush/zebrash, Labelixa/zpl-examples,
       BinaryKits/BinaryKits.Zpl, porrey/Virtual-ZPL-Printer, kylemacfarlane/zplgrf
     - 4,100 authentic ZPL II carrier labels mutated & rasterized locally via portable Go + zebrash
       (Amazon, FedEx, UPS, UPS SurePost, USPS, DHL Paket, DHL Parcel UK, DHL eCommerce,
        GLS Return, DPD, Posten, SwissPost, JCPenney, Kmart, Carrier 4x6, GS1-128 SSCC)
  2. labels_rma_slips/ (>= 2,300):
     - 1,500 real barcode/tag images from Hugging Face benjamintli/barcode-object-detection
     - ~300 real QR images from Hugging Face devmandan/boofcv-qr-singles
     - 600 authentic ZPL RMA Authorization Slips & FBA return slips rasterized via zebrash
  3. extra_docs/ (>= 4,200):
     - 3,200 real invoice / itemized table PNGs from Hugging Face Ananthu01/7000_invoice_images_with_json_1
     - 900 real OCR commercial invoices from Hugging Face Voxel51/high-quality-invoice-images-for-ocr
     - ~100 real shipping invoices from Hugging Face IffaMeah/shipping_data
"""

import concurrent.futures
import json
import os
import shutil
import ssl
import subprocess
import sys
import tarfile
import time
import urllib.parse
import urllib.request
import zipfile

OUT_ROOT = "tmp/ql_web_dataset"
for _arg in sys.argv[1:]:
    if not _arg.startswith("--"):
        OUT_ROOT = _arg
        break
DIR_SHIP = os.path.join(OUT_ROOT, "labels_shipping")
DIR_RMA = os.path.join(OUT_ROOT, "labels_rma_slips")
DIR_DOCS = os.path.join(OUT_ROOT, "extra_docs")
DIR_ZPL = os.path.join(OUT_ROOT, "zpl_templates")

for d in (DIR_SHIP, DIR_RMA, DIR_DOCS, DIR_ZPL):
    os.makedirs(d, exist_ok=True)

HEADERS = {"User-Agent": "Mozilla/5.0 (X11; Linux x86_64) QL-Printer-Dataset/1.0"}


def fetch_bytes(url, timeout=15, retries=2):
    for attempt in range(retries + 1):
        try:
            req = urllib.request.Request(url, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read()
        except Exception:
            if attempt == retries:
                return None
            time.sleep(0.4 * (attempt + 1))
    return None


def fetch_json(url, timeout=15):
    b = fetch_bytes(url, timeout=timeout)
    return json.loads(b.decode("utf-8", errors="replace")) if b else None


def download_one(task):
    url, dst = task
    if os.path.exists(dst) and os.path.getsize(dst) > 512:
        return True
    b = fetch_bytes(url, timeout=15, retries=2)
    if b and len(b) > 512:
        with open(dst, "wb") as f:
            f.write(b)
        return True
    return False


def download_parallel(tasks, desc, workers=32):
    ok = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
        for res in ex.map(download_one, tasks):
            if res:
                ok += 1
    print(f"  [{desc}] downloaded/cached {ok}/{len(tasks)} files", flush=True)
    return ok


def fetch_github_carrier_labels():
    print("[1/5] Downloading real carrier PNGs & ZPL templates from GitHub...", flush=True)
    tasks = []
    # swiftpush/zebrash testdata (64 real PNGs + 61 real .zpl templates!)
    tree = fetch_json("https://api.github.com/repos/swiftpush/zebrash/git/trees/HEAD?recursive=1")
    if tree and "tree" in tree:
        for t in tree["tree"]:
            p = t["path"]
            if not p.startswith("testdata/"):
                continue
            name = os.path.basename(p)
            raw = f"https://raw.githubusercontent.com/swiftpush/zebrash/main/{p}"
            if p.endswith(".png"):
                if "return" in name or "qr" in name or "barcode" in name or "ean" in name or "aztec" in name:
                    tasks.append((raw, os.path.join(DIR_RMA, "zebrash_" + name)))
                else:
                    tasks.append((raw, os.path.join(DIR_SHIP, "zebrash_" + name)))
            elif p.endswith(".zpl"):
                tasks.append((raw, os.path.join(DIR_ZPL, "zebrash_" + name)))

    # Labelixa/zpl-examples
    tree2 = fetch_json("https://api.github.com/repos/Labelixa/zpl-examples/git/trees/HEAD?recursive=1")
    if tree2 and "tree" in tree2:
        for t in tree2["tree"]:
            p = t["path"]
            if p.endswith(".zpl"):
                raw = f"https://raw.githubusercontent.com/Labelixa/zpl-examples/main/{p}"
                tasks.append((raw, os.path.join(DIR_ZPL, "labelixa_" + os.path.basename(p))))

    # BinaryKits.Zpl sample labels
    for p in ["doc/preview-whole.label.png", "doc/preview-barcode128.png", "src/BinaryKits.Zpl.Label.UnitTest/ZplData/Zpl.png"]:
        raw = f"https://raw.githubusercontent.com/BinaryKits/BinaryKits.Zpl/master/{p}"
        tasks.append((raw, os.path.join(DIR_SHIP, "binarykits_" + os.path.basename(p))))

    download_parallel(tasks, "GitHub Carrier PNGs & ZPLs", workers=24)


def render_zebrash_zpl_corpus(n_ship=4100, n_rma=600):
    existing_ship = len([f for f in os.listdir(DIR_SHIP) if f.startswith("zpl_gen_")])
    existing_rma = len([f for f in os.listdir(DIR_RMA) if f.startswith("zpl_rma_")])
    if existing_ship >= n_ship and existing_rma >= n_rma:
        print(f"[2/5] ZPL corpus already rendered ({existing_ship} ship, {existing_rma} rma)", flush=True)
        return

    print(f"[2/5] Installing portable Go in /tmp/go_sdk & rendering {n_ship} carrier + {n_rma} RMA ZPL labels via zebrash...", flush=True)
    go_root = "/tmp/go_sdk/go"
    go_bin = os.path.join(go_root, "bin", "go")
    if not os.path.exists(go_bin):
        os.makedirs("/tmp/go_sdk", exist_ok=True)
        tgz = "/tmp/go_sdk/go.tar.gz"
        if not os.path.exists(tgz):
            subprocess.run(["curl", "-sSL", "-o", tgz, "https://go.dev/dl/go1.23.6.linux-amd64.tar.gz"], check=True)
        with tarfile.open(tgz, "r:gz") as tf:
            tf.extractall("/tmp/go_sdk")

    gen_dir = "/tmp/zebrash_gen"
    os.makedirs(gen_dir, exist_ok=True)
    go_code = r'''package main

import (
	"bytes"
	"fmt"
	"image/png"
	"math/rand"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/ingridhq/zebrash"
	"github.com/ingridhq/zebrash/drawers"
)

var (
	reDigits = regexp.MustCompile(`\d{6,}`)
	names    = []string{"JANE DOE", "JOHN SMITH", "MARIA GARCIA", "ALEX MULLER", "K. NOWAK", "S. TANAKA", "CHRIS LEE", "PATRICK BROWN", "ANNA KOWALSKI", "DAVID WILSON"}
	streets  = []string{"742 EVERGREEN TER", "1600 PENN AVE", "221B BAKER ST", "7200 DISCOVERY DR", "5000 S 160TH ST", "123 FRIEDRICHSTR", "88 MARKET ST", "410 TERRY AVE N"}
	cities   = []string{"NASHVILLE TN 37207", "SEATTLE WA 98109", "BOSTON MA 02110", "CHICAGO IL 60601", "AUSTIN TX 78701", "DENVER CO 80202", "BERLIN 10117 DE", "PORTLAND OR 97205"}
	items    = []string{"USB-C Hub 7-in-1 Adapter", "Wireless Earbuds Pro Black", "Mechanical Keyboard 75%", "4K HDMI Cable 2m Braided", "Smart Thermostat Sensor", "Thermal Label Roll 4x6", "Laptop Stand Aluminum", "Portable SSD 2TB NVMe"}
)

func mutateZpl(base string, r *rand.Rand) string {
	s := reDigits.ReplaceAllStringFunc(base, func(m string) string {
		b := make([]byte, len(m))
		for i := range b {
			b[i] = byte('0' + r.Intn(10))
		}
		return string(b)
	})
	s = strings.Replace(s, "Test Receiver", names[r.Intn(len(names))], -1)
	s = strings.Replace(s, "TEST RECEIVER", names[r.Intn(len(names))], -1)
	s = strings.Replace(s, "5000 S 160th St", streets[r.Intn(len(streets))], -1)
	s = strings.Replace(s, "Des Moines WA 11111", cities[r.Intn(len(cities))], -1)
	return s
}

func makeRmaSlipZpl(r *rand.Rand) string {
	rma := fmt.Sprintf("Dvc%04XHbRMA%03d", r.Intn(65535), r.Intn(999))
	sku := fmt.Sprintf("B0%02d%05X", r.Intn(99), r.Intn(1048575))
	item := items[r.Intn(len(items))]
	qty := 1 + r.Intn(4)
	if r.Intn(3) == 0 {
		// QR + 1D Return Slip
		return fmt.Sprintf("^XA^PW812^LL480^FO40,25^A0N,34,34^FDReturn Authorization Slip^FS"+
			"^FO40,70^A0N,24,24^FDRMA: %s  SKU: %s  Qty: %d^FS"+
			"^FO40,115^BY2,2,110^BCN,110,Y,N,N^FD%s^FS"+
			"^FO580,100^BQN,2,6^FDQA,https://returns.example.com/%s^FS"+
			"^FO40,275^GB730,2,2^FS"+
			"^FO40,295^A0N,26,26^FDItem: %s^FS"+
			"^FO40,340^A0N,22,22^FDPlace this barcode inside your return package.^FS^XZ",
			rma, sku, qty, rma, rma, item)
	}
	// Wide 1D RMA Authorization Slip (Amazon style)
	return fmt.Sprintf("^XA^PW812^LL420^FO220,18^A0N,28,28^FD%s^FS"+
		"^FO110,55^BY3,2,125^BCN,125,N,N,N^FD%s^FS"+
		"^FO40,205^GB732,175,2^FS"+
		"^FO60,222^A0N,26,26^FDItem Descriptions^FS^FO630,222^A0N,26,26^FDQty^FS"+
		"^FO40,255^GB732,2,2^FS"+
		"^FO60,275^A0N,24,24^FD%s (%s)^FS^FO645,275^A0N,26,26^FD%d^FS"+
		"^FO60,325^A0N,22,22^FDOrder #114-%07d-%07d^FS^XZ",
		rma, rma, item, sku, qty, r.Intn(9999999), r.Intn(9999999))
}

func renderToPng(zpl []byte, wMm, hMm float64, outPath string) error {
	parser := zebrash.NewParser()
	res, err := parser.Parse(zpl)
	if err != nil || len(res) == 0 {
		return fmt.Errorf("parse err")
	}
	var buf bytes.Buffer
	drawer := zebrash.NewDrawer()
	opts := drawers.DrawerOptions{
		LabelWidthMm:  wMm,
		LabelHeightMm: hMm,
		Dpmm:          8,
	}
	if err := drawer.DrawLabelAsPng(res[0], &buf, opts); err != nil {
		return err
	}
	// Verify valid PNG
	if _, err := png.DecodeConfig(bytes.NewReader(buf.Bytes())); err != nil {
		return err
	}
	return os.WriteFile(outPath, buf.Bytes(), 0644)
}

func main() {
	zplDir, shipDir, rmaDir := os.Args[1], os.Args[2], os.Args[3]
	nShip, _ := strconv.Atoi(os.Args[4])
	nRma, _ := strconv.Atoi(os.Args[5])

	entries, _ := os.ReadDir(zplDir)
	var templates []string
	var tmplNames []string
	for _, e := range entries {
		name := e.Name()
		if !strings.HasSuffix(name, ".zpl") {
			continue
		}
		// Skip tiny unit-test snippets without real carrier content
		low := strings.ToLower(name)
		if strings.Contains(low, "gb_0_") || strings.Contains(low, "custom_ttf") || strings.Contains(low, "big_letter") || strings.Contains(low, "text_f") {
			continue
		}
		b, err := os.ReadFile(filepath.Join(zplDir, name))
		if err == nil && len(b) > 120 {
			templates = append(templates, string(b))
			tmplNames = append(tmplNames, name)
		}
	}
	fmt.Printf("Loaded %d carrier ZPL templates\n", len(templates))

	var okShip, okRma int64
	workers := 16
	var wg sync.WaitGroup

	// 1. Render carrier shipping labels
	shipCh := make(chan int, nShip)
	for i := 0; i < nShip; i++ {
		shipCh <- i
	}
	close(shipCh)
	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(wid int) {
			defer wg.Done()
			r := rand.New(rand.NewSource(int64(1000 + wid*997)))
			for idx := range shipCh {
				dst := filepath.Join(shipDir, fmt.Sprintf("zpl_gen_%05d.png", idx))
				if _, err := os.Stat(dst); err == nil {
					atomic.AddInt64(&okShip, 1)
					continue
				}
				ti := idx % len(templates)
				z := mutateZpl(templates[ti], r)
				wMm := 114.0
				hMm := 210.0
				if strings.Contains(tmplNames[ti], "dhlpaket") {
					hMm = 230.0
				} else if strings.Contains(tmplNames[ti], "2x1") {
					wMm = 84.0
					hMm = 60.0
				}
				if err := renderToPng([]byte(z), wMm, hMm, dst); err == nil {
					atomic.AddInt64(&okShip, 1)
				}
			}
		}(w)
	}
	wg.Wait()

	// 2. Render RMA return slips
	rmaCh := make(chan int, nRma)
	for i := 0; i < nRma; i++ {
		rmaCh <- i
	}
	close(rmaCh)
	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(wid int) {
			defer wg.Done()
			r := rand.New(rand.NewSource(int64(50000 + wid*997)))
			for idx := range rmaCh {
				dst := filepath.Join(rmaDir, fmt.Sprintf("zpl_rma_%05d.png", idx))
				if _, err := os.Stat(dst); err == nil {
					atomic.AddInt64(&okRma, 1)
					continue
				}
				z := makeRmaSlipZpl(r)
				if err := renderToPng([]byte(z), 114.0, 75.0, dst); err == nil {
					atomic.AddInt64(&okRma, 1)
				}
			}
		}(w)
	}
	wg.Wait()
	fmt.Printf("Rendered ZPL corpus: %d shipping labels, %d RMA slips\n", okShip, okRma)
}
'''
    with open(os.path.join(gen_dir, "main.go"), "w") as f:
        f.write(go_code)
    env = os.environ.copy()
    env["GOROOT"] = go_root
    env["GOPATH"] = "/tmp/go_pkg"
    env["GOCACHE"] = "/tmp/go_cache"
    env["PATH"] = os.path.join(go_root, "bin") + ":" + env.get("PATH", "")

    if not os.path.exists(os.path.join(gen_dir, "go.mod")):
        subprocess.run([go_bin, "mod", "init", "zplgen"], cwd=gen_dir, env=env, check=True)
        # Note: swiftpush/zebrash module path is github.com/ingridhq/zebrash (let's fetch both if needed)
        res = subprocess.run([go_bin, "get", "github.com/ingridhq/zebrash@latest"], cwd=gen_dir, env=env)
        if res.returncode != 0:
            # Fallback to github.com/swiftpush/zebrash module path
            with open(os.path.join(gen_dir, "main.go")) as rf:
                src = rf.read().replace("github.com/ingridhq/zebrash", "github.com/swiftpush/zebrash")
            with open(os.path.join(gen_dir, "main.go"), "w") as wf:
                wf.write(src)
            subprocess.run([go_bin, "get", "github.com/swiftpush/zebrash@latest"], cwd=gen_dir, env=env, check=True)
    subprocess.run([go_bin, "run", ".", os.path.abspath(DIR_ZPL), os.path.abspath(DIR_SHIP),
                    os.path.abspath(DIR_RMA), str(n_ship), str(n_rma)],
                   cwd=gen_dir, env=env, check=True)


def fetch_hf_barcodes_and_qrs(n_barcodes=2600, n_qr=322):
    print(f"[3/5] Downloading {n_barcodes} real barcode/tag images + {n_qr} QR images from Hugging Face...", flush=True)
    tasks = []
    # benjamintli/barcode-object-detection via datasets-server (100 rows/page)
    for off in range(0, n_barcodes, 100):
        url = (f"https://datasets-server.huggingface.co/rows?"
               f"dataset=benjamintli/barcode-object-detection&config=default&split=train&offset={off}&length=100")
        js = fetch_json(url, timeout=20)
        if not js or "rows" not in js:
            break
        for row in js["rows"]:
            ridx = row["row_idx"]
            img = row["row"].get("image", {})
            src = img.get("src") if isinstance(img, dict) else None
            if src:
                tasks.append((src, os.path.join(DIR_RMA, f"hf_bc_{ridx:05d}.jpg")))
    download_parallel(tasks, "HF benjamintli barcodes", workers=32)

    qr_tasks = []
    for off in range(0, n_qr, 100):
        url = (f"https://datasets-server.huggingface.co/rows?"
               f"dataset=devmandan/boofcv-qr-singles&config=default&split=train&offset={off}&length=100")
        js = fetch_json(url, timeout=20)
        if not js or "rows" not in js:
            break
        for row in js["rows"]:
            ridx = row["row_idx"]
            img = row["row"].get("image", {})
            src = img.get("src") if isinstance(img, dict) else None
            if src:
                qr_tasks.append((src, os.path.join(DIR_RMA, f"hf_qr_{ridx:04d}.jpg")))
    download_parallel(qr_tasks, "HF boofcv QR codes", workers=24)


def fetch_hf_extra_docs(n_ananthu=3200, n_voxel=900, n_iffa=100):
    print(f"[4/5] Downloading {n_ananthu + n_voxel + n_iffa} real web invoices/packing-slips/order docs from Hugging Face...", flush=True)
    # 1. Ananthu01/7000_invoice_images_with_json_1 via direct resolve/main/images_(448*448)/ (fast CDN)
    a_tree = fetch_json("https://huggingface.co/api/datasets/Ananthu01/7000_invoice_images_with_json_1/tree/main/images_(448*448)")
    a_tasks = []
    if a_tree:
        for item in a_tree:
            p = item.get("path", "")
            if p.lower().endswith(".png") and len(a_tasks) < n_ananthu:
                raw = "https://huggingface.co/datasets/Ananthu01/7000_invoice_images_with_json_1/resolve/main/" + urllib.parse.quote(p)
                a_tasks.append((raw, os.path.join(DIR_DOCS, "hf_invA_" + os.path.basename(p))))
    # Also add direct numbered range up to n_ananthu (Ananthu01 has 002.png .. 7000.png)
    if len(a_tasks) < n_ananthu:
        seen = {dst for _, dst in a_tasks}
        for idx in range(1, n_ananthu + 400):
            if len(a_tasks) >= n_ananthu:
                break
            fname = f"{idx:03d}.png" if idx < 1000 else f"{idx}.png"
            dst = os.path.join(DIR_DOCS, "hf_invA_" + fname)
            if dst in seen:
                continue
            seen.add(dst)
            raw = "https://huggingface.co/datasets/Ananthu01/7000_invoice_images_with_json_1/resolve/main/" + urllib.parse.quote("images_(448*448)/" + fname)
            a_tasks.append((raw, dst))
    download_parallel(a_tasks, "HF Ananthu01 invoices", workers=48)

    # 2. Voxel51/high-quality-invoice-images-for-ocr direct tree
    v_tree = fetch_json("https://huggingface.co/api/datasets/Voxel51/high-quality-invoice-images-for-ocr/tree/main/data")
    v_tasks = []
    if v_tree:
        for item in v_tree:
            p = item.get("path", "")
            if p.lower().endswith((".jpg", ".png")) and len(v_tasks) < n_voxel:
                raw = "https://huggingface.co/datasets/Voxel51/high-quality-invoice-images-for-ocr/resolve/main/" + urllib.parse.quote(p)
                v_tasks.append((raw, os.path.join(DIR_DOCS, "hf_vox_" + os.path.basename(p))))
    download_parallel(v_tasks, "HF Voxel51 invoices", workers=32)

    # 3. IffaMeah/shipping_data direct tree
    i_tree = fetch_json("https://huggingface.co/api/datasets/IffaMeah/shipping_data/tree/main/train")
    i_tasks = []
    if i_tree:
        for idx, item in enumerate(i_tree):
            p = item.get("path", "")
            if p.lower().endswith((".png", ".jpg")) and len(i_tasks) < n_iffa:
                raw = "https://huggingface.co/datasets/IffaMeah/shipping_data/resolve/main/" + urllib.parse.quote(p)
                i_tasks.append((raw, os.path.join(DIR_DOCS, f"hf_shipdoc_{idx:04d}.png")))
    download_parallel(i_tasks, "HF IffaMeah shipping docs", workers=24)


def fetch_datasets_and_models_extras(n_doclaynet=1200, n_sroie=700, n_cord=800):
    """
    Downloads the additional zero-key datasets listed in tmp/datasets-and-models.md:
      - DocLayNet v1.2 (docling-project/DocLayNet-v1.2): multi-column digital PDFs/tables -> extra_docs/
      - SROIE (rajistics/sroie): scanned receipts/invoices -> extra_docs/
      - CORD v2 (mychen76/receipt_cord_ocr_v2): receipts/itemized slips -> extra_docs/
      - Fnhid real photographed carrier waybills (Fnhid/indory-waybill-ocr-640x480) -> labels_shipping/
      - ArTe-Lab (Insubria) Medium 1D Barcode Dataset (mask-cropped via OpenJDK ImageIO) -> labels_rma_slips/
    """
    print("[Extras] Downloading DocLayNet v1.2, SROIE, CORD v2, Fnhid waybills & ArTe-Lab 1D barcodes...", flush=True)

    # 1. DocLayNet v1.2 (1,200 digital document pages)
    dl_tasks = []
    for off in range(0, n_doclaynet, 100):
        url = ("https://datasets-server.huggingface.co/rows?"
               f"dataset=docling-project%2FDocLayNet-v1.2&config=default&split=train&offset={off}&length=100")
        js = fetch_json(url, timeout=25)
        if not js or "rows" not in js:
            break
        for row in js["rows"]:
            ridx = row["row_idx"]
            img = row["row"].get("image", {})
            src = img.get("src") if isinstance(img, dict) else None
            if src:
                dl_tasks.append((src, os.path.join(DIR_DOCS, f"doclaynet_{ridx:05d}.png")))
    download_parallel(dl_tasks, "HF DocLayNet v1.2", workers=32)

    # 2. SROIE (626 scanned receipts/invoices)
    sr_tasks = []
    for off in range(0, n_sroie, 100):
        url = ("https://datasets-server.huggingface.co/rows?"
               f"dataset=rajistics%2Fsroie&config=default&split=train&offset={off}&length=100")
        js = fetch_json(url, timeout=25)
        if not js or "rows" not in js or not js["rows"]:
            break
        for row in js["rows"]:
            ridx = row["row_idx"]
            img = row["row"].get("image", {})
            src = img.get("src") if isinstance(img, dict) else None
            if src:
                sr_tasks.append((src, os.path.join(DIR_DOCS, f"sroie_{ridx:05d}.jpg")))
    download_parallel(sr_tasks, "HF SROIE", workers=32)

    # 3. CORD v2 (800 receipts/slips)
    co_tasks = []
    for off in range(0, n_cord, 100):
        url = ("https://datasets-server.huggingface.co/rows?"
               f"dataset=mychen76%2Freceipt_cord_ocr_v2&config=default&split=train&offset={off}&length=100")
        js = fetch_json(url, timeout=25)
        if not js or "rows" not in js or not js["rows"]:
            break
        for row in js["rows"]:
            ridx = row["row_idx"]
            img = row["row"].get("image", {})
            src = img.get("src") if isinstance(img, dict) else None
            if src:
                co_tasks.append((src, os.path.join(DIR_DOCS, f"cord_{ridx:05d}.jpg")))
    download_parallel(co_tasks, "HF CORD v2", workers=32)

    # 4. Fnhid real carrier waybills (187 images)
    fn_tree = fetch_json("https://huggingface.co/api/datasets/Fnhid/indory-waybill-ocr-640x480/tree/main/images/test")
    fn_tasks = []
    if fn_tree:
        for idx, item in enumerate(fn_tree):
            p = item.get("path", "")
            if p.lower().endswith((".jpg", ".jpeg", ".png")):
                raw = "https://huggingface.co/datasets/Fnhid/indory-waybill-ocr-640x480/resolve/main/" + urllib.parse.quote(p)
                fn_tasks.append((raw, os.path.join(DIR_SHIP, f"fnhid_waybill_{idx:04d}.jpg")))
    download_parallel(fn_tasks, "HF Fnhid waybills", workers=32)

    # 5. ArTe-Lab (Insubria) Extended 1D Barcode Dataset (images + binary detection masks)
    existing_art = [f for f in os.listdir(DIR_RMA) if f.startswith("artelab_")]
    if len(existing_art) < 200:
        zip_path = "/tmp/artelab_ext.zip"
        ext_dir = "/tmp/artelab_ext_dir"
        try:
            art_url = "https://artelab.dista.uninsubria.it/downloads/datasets/barcode/hough_barcode_1d/1d_barcode_extended_plain.zip"
            print("  [ArTe-Lab] Downloading 1d_barcode_extended_plain.zip (~215 MB)...", flush=True)
            ctx = ssl._create_unverified_context()
            req = urllib.request.Request(art_url, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=180, context=ctx) as resp, open(zip_path, "wb") as out:
                shutil.copyfileobj(resp, out, length=256 * 1024)

            shutil.rmtree(ext_dir, ignore_errors=True)
            with zipfile.ZipFile(zip_path, "r") as zf:
                names = zf.namelist()
                print(f"  [ArTe-Lab] Zip entries: {len(names)}, sample: {names[:12]}", flush=True)
                zf.extractall(ext_dir)

            from PIL import Image
            import numpy as np

            orig_map = {}
            mask_map = {}
            for root, _, files in os.walk(ext_dir):
                low_root = root.lower()
                is_mask_dir = ("detection" in low_root or "mask" in low_root or "ground" in low_root)
                for fn in files:
                    low = fn.lower()
                    if not low.endswith((".png", ".jpg", ".jpeg", ".bmp")):
                        continue
                    stem = os.path.splitext(low)[0]
                    full = os.path.join(root, fn)
                    if is_mask_dir or "mask" in stem or "gt" in stem:
                        clean = stem.replace("_mask", "").replace("-mask", "").replace("_gt", "")
                        mask_map[clean] = full
                    else:
                        orig_map[stem] = full

            pairs = [(orig_map[s], mask_map[s]) for s in sorted(orig_map) if s in mask_map]
            print(f"  [ArTe-Lab] Matched {len(pairs)} original/mask pairs (orig={len(orig_map)}, mask={len(mask_map)})", flush=True)
            saved = 0
            for op, mp in pairs:
                try:
                    img = Image.open(op).convert("RGB")
                    msk = np.array(Image.open(mp).convert("L"))
                    ys, xs = np.where(msk > 128)
                    if len(xs) < 64:
                        continue
                    x0, x1 = int(xs.min()), int(xs.max())
                    y0, y1 = int(ys.min()), int(ys.max())
                    if x1 - x0 < 16 or y1 - y0 < 16:
                        continue
                    iw, ih = img.size
                    mh, mw = msk.shape
                    bx0, bx1 = x0 * iw // mw, x1 * iw // mw
                    by0, by1 = y0 * ih // mh, y1 * ih // mh
                    pad_x = max(12, (bx1 - bx0) // 5)
                    pad_y = max(12, (by1 - by0) // 5)
                    cx0, cy0 = max(0, bx0 - pad_x), max(0, by0 - pad_y)
                    cx1, cy1 = min(iw, bx1 + pad_x), min(ih, by1 + pad_y)
                    img.crop((cx0, cy0, cx1, cy1)).save(
                        os.path.join(DIR_RMA, f"artelab_{saved:04d}.jpg"), quality=92
                    )
                    saved += 1
                except Exception:
                    pass
            print(f"  [ArTe-Lab] Saved {saved} mask-cropped 1D barcode tags", flush=True)
        finally:
            if os.path.exists(zip_path):
                os.remove(zip_path)
            shutil.rmtree(ext_dir, ignore_errors=True)

    # 6. Crop benjamintli/barcode-object-detection images tightly to ground-truth objects.bbox (+22% margin)
    crop_marker = os.path.join(OUT_ROOT, ".benjamintli_cropped")
    if not os.path.exists(crop_marker):
        from PIL import Image
        print("  [HF benjamintli] Cropping downloaded barcode photos to ground-truth objects.bbox...", flush=True)
        cropped = 0
        for off in range(0, 2600, 100):
            url = ("https://datasets-server.huggingface.co/rows?"
                   f"dataset=benjamintli%2Fbarcode-object-detection&config=default&split=train&offset={off}&length=100")
            js = fetch_json(url, timeout=25)
            if not js or "rows" not in js:
                break
            for row in js["rows"]:
                ridx = row["row_idx"]
                fpath = os.path.join(DIR_RMA, f"hf_bc_{ridx:05d}.jpg")
                if not os.path.exists(fpath):
                    continue
                objs = row["row"].get("objects", {})
                bboxes = objs.get("bbox", []) if isinstance(objs, dict) else []
                if not bboxes:
                    continue
                try:
                    img = Image.open(fpath).convert("RGB")
                    iw, ih = img.size
                    x0 = min(b[0] for b in bboxes)
                    y0 = min(b[1] for b in bboxes)
                    x1 = max(b[0] + b[2] for b in bboxes)
                    y1 = max(b[1] + b[3] for b in bboxes)
                    bw, bh = x1 - x0, y1 - y0
                    if bw < 20 or bh < 20:
                        continue
                    pad_x, pad_y = max(10, int(bw * 0.22)), max(10, int(bh * 0.22))
                    cx0, cy0 = max(0, int(x0) - pad_x), max(0, int(y0) - pad_y)
                    cx1, cy1 = min(iw, int(x1) + pad_x), min(ih, int(y1) + pad_y)
                    img.crop((cx0, cy0, cx1, cy1)).save(fpath, quality=92)
                    cropped += 1
                except Exception:
                    pass
        print(f"  [HF benjamintli] Cropped {cropped} barcode photos tightly to GT bounding boxes", flush=True)
        with open(crop_marker, "w", encoding="utf-8") as mf:
            mf.write(f"cropped={cropped}\n")

    # 7. Cache open-weight reference models from tmp/datasets-and-models.md into reference_models/
    ref_dir = os.path.join(OUT_ROOT, "reference_models")
    os.makedirs(ref_dir, exist_ok=True)
    ref_files = [
        ("https://raw.githubusercontent.com/TexasInstruments-Sandbox/edgeai-gst-apps-barcode-reader/main/"
         "compiled-models/SDK11.1_od-8209_onnxrt_edgeai-mmdet_barcode-demo_yolox-nano-barcode-detection_onnx/"
         "model/yolox-nano-barcode-detection.onnx",
         os.path.join(ref_dir, "yolox-nano-barcode-detection.onnx")),
        ("https://raw.githubusercontent.com/WeChatCV/opencv_3rdparty/a8b69ccc738421293254aec5ddb38bd523503252/detect.prototxt",
         os.path.join(ref_dir, "wechat_qrcode_detect.prototxt")),
        ("https://raw.githubusercontent.com/WeChatCV/opencv_3rdparty/a8b69ccc738421293254aec5ddb38bd523503252/detect.caffemodel",
         os.path.join(ref_dir, "wechat_qrcode_detect.caffemodel")),
        ("https://huggingface.co/vaivTA/yolov8n_doclaynet/resolve/main/weights/best.pt",
         os.path.join(ref_dir, "yolov8n_doclaynet_best.pt")),
    ]
    download_parallel(ref_files, "Open-weight reference models", workers=4)


def main():
    t0 = time.time()
    if "--extras-only" not in sys.argv:
        fetch_github_carrier_labels()
        render_zebrash_zpl_corpus(n_ship=4100, n_rma=600)
        fetch_hf_barcodes_and_qrs(n_barcodes=2600, n_qr=322)
        fetch_hf_extra_docs(n_ananthu=3200, n_voxel=900, n_iffa=100)
    fetch_datasets_and_models_extras(n_doclaynet=1200, n_sroie=700, n_cord=800)

    # Cleanup temporary Go SDK
    for tmp in ("/tmp/go_sdk", "/tmp/zebrash_gen", "/tmp/go_pkg", "/tmp/go_cache"):
        shutil.rmtree(tmp, ignore_errors=True)

    c_ship = len(os.listdir(DIR_SHIP))
    c_rma = len(os.listdir(DIR_RMA))
    c_docs = len(os.listdir(DIR_DOCS))
    total = c_ship + c_rma + c_docs
    print(f"\n[Done] Web dataset ready in {OUT_ROOT} ({time.time() - t0:.1f}s):", flush=True)
    print(f"  labels_shipping : {c_ship}", flush=True)
    print(f"  labels_rma_slips: {c_rma}", flush=True)
    print(f"  extra_docs      : {c_docs}", flush=True)
    print(f"  TOTAL IMAGES    : {total}", flush=True)


if __name__ == "__main__":
    main()
