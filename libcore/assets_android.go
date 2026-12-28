//go:build android

package libcore

import (
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"strconv"

	"golang.org/x/mobile/asset"
)

func extractAssets() {
	useOfficialAssets := intfNB4A.UseOfficialAssets()

	extract := func(name string) {
		err := extractAssetName(name, useOfficialAssets)
		if err != nil {
			log.Println("Extract", name, "failed:", err)
		}
	}

	extract(geoipDat)
	extract(geositeDat)
	extract(yacdDstFolder)
}

// 这里解压的是 apk 里面的
func extractAssetName(name string, useOfficialAssets bool) error {
	// 支持非官方源的，就是 replaceable，放 Android 目录
	// 不支持非官方源的，就放 file 目录
	replaceable := true

	var version string
	var apkPrefix string
	switch name {
	case geoipDat:
		version = geoipVersion
		apkPrefix = apkAssetPrefixSingBox
	case geositeDat:
		version = geositeVersion
		apkPrefix = apkAssetPrefixSingBox
	case yacdDstFolder:
		version = yacdVersion
		replaceable = false
	}

	var dir string
	if !replaceable {
		dir = internalAssetsPath
	} else {
		dir = externalAssetsPath
	}
	dstName := dir + name

	var localVersion string
	var assetVersion string

	// loadAssetVersion from APK
	loadAssetVersion := func() error {
		av, err := asset.Open(apkPrefix + version)
		if err != nil {
			if replaceable {
				// The Android asset wrapper does not distinguish missing files.
				// A wholly omitted Geo pair is optional; a lone archive is not.
				archive, archiveErr := asset.Open(apkPrefix + name + ".xz")
				if archiveErr != nil {
					return nil
				}
				archive.Close()
			}
			return fmt.Errorf("open version in assets: %w", err)
		}
		b, err := io.ReadAll(av)
		av.Close()
		if err != nil {
			return fmt.Errorf("read internal version: %v", err)
		}
		assetVersion = string(b)
		if assetVersion == "" {
			return fmt.Errorf("empty bundled asset version")
		}
		return nil
	}
	if err := loadAssetVersion(); err != nil {
		return err
	}
	if assetVersion == "" {
		return nil
	}

	var doExtract bool

	if _, err := os.Stat(dstName); err != nil {
		// assetFileMissing
		doExtract = true
	} else if useOfficialAssets || !replaceable {
		// 官方源升级
		b, err := os.ReadFile(dir + version)
		if err != nil {
			// versionFileMissing
			doExtract = true
		} else {
			localVersion = string(b)
			if localVersion == "Custom" {
				doExtract = false
			} else {
				av, err := strconv.ParseUint(assetVersion, 10, 64)
				if err != nil {
					doExtract = assetVersion != localVersion
				} else {
					lv, err := strconv.ParseUint(localVersion, 10, 64)
					doExtract = err != nil || av > lv
				}
			}
		}
	} else {
		//非官方源不升级
	}

	if !doExtract {
		return nil
	}

	extractXz := func(f asset.File) error {
		staging, err := os.MkdirTemp(filepath.Dir(dstName), ".sakurabox-geo-")
		if err != nil {
			f.Close()
			return err
		}
		defer os.RemoveAll(staging)
		archive := filepath.Join(staging, name+".xz")
		if err := extractAsset(f, archive); err != nil {
			return err
		}
		database := filepath.Join(staging, name)
		if err := Unxz(archive, database); err != nil {
			return fmt.Errorf("extract xz: %w", err)
		}
		return os.Rename(database, dstName)
	}

	extracZip := func(f asset.File, outDir string) error {
		tmpZipName := dstName + ".zip"
		err := extractAsset(f, tmpZipName)
		if err == nil {
			err = Unzip(tmpZipName, outDir)
			os.Remove(tmpZipName)
		}
		if err != nil {
			return fmt.Errorf("extract zip: %v", err)
		}
		return nil
	}

	if replaceable {
		f, err := asset.Open(apkPrefix + name + ".xz")
		if err != nil {
			return fmt.Errorf("open bundled database: %w", err)
		}
		if err = extractXz(f); err != nil {
			return err
		}
	} else {
		f, err := asset.Open("yacd.zip")
		if err != nil {
			return fmt.Errorf("open bundled dashboard: %w", err)
		}
		if err = os.RemoveAll(dstName); err != nil {
			f.Close()
			return err
		}
		if err = extracZip(f, internalAssetsPath); err != nil {
			return err
		}
		m, err := filepath.Glob(internalAssetsPath + "/Yacd-*")
		if err != nil {
			return fmt.Errorf("glob Yacd: %v", err)
		}
		if len(m) != 1 {
			return fmt.Errorf("glob Yacd found %d result, expect 1", len(m))
		}
		err = os.Rename(m[0], dstName)
		if err != nil {
			return fmt.Errorf("rename Yacd: %v", err)
		}

	}

	o, err := os.Create(dir + version)
	if err != nil {
		return fmt.Errorf("create version: %v", err)
	}
	_, err = io.WriteString(o, assetVersion)
	o.Close()
	return err
}

func extractAsset(i asset.File, path string) error {
	defer i.Close()
	o, err := os.Create(path)
	if err != nil {
		return err
	}
	defer o.Close()
	_, err = io.Copy(o, i)
	if err == nil {
		log.Println("Extract >>", path)
	}
	return err
}
