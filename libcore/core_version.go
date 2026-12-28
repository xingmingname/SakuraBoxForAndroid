package libcore

import (
	"runtime"
	"runtime/debug"
	"strings"
	"unicode"

	"github.com/sagernet/sing-box/constant"
)

const (
	sudokuFeature = "with_sudoku"
	nakisFeature  = "with_nakis"
)

func versionFeatures(buildTags string) string {
	features := strings.FieldsFunc(buildTags, func(r rune) bool { return r == ',' || unicode.IsSpace(r) })
	count := 0
	for _, feature := range features {
		if feature != sudokuFeature && feature != nakisFeature {
			features[count] = feature
			count++
		}
	}
	features = append(features[:count], sudokuFeature, nakisFeature)
	return strings.Join(features, ",")
}

func VersionBox() string {
	var tags string
	if info, loaded := debug.ReadBuildInfo(); loaded {
		for _, setting := range info.Settings {
			if setting.Key == "-tags" {
				tags = setting.Value
				break
			}
		}
	}
	return strings.Join([]string{
		"sing-box: " + constant.Version,
		runtime.Version() + "@" + runtime.GOOS + "/" + runtime.GOARCH,
		versionFeatures(tags),
	}, "\n")
}
