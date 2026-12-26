package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"runtime"

	"cfa/native/app"

	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

// Exit IP picker (MihomoExit fork): helpers that let the Android service layer
// inspect the effective raw config and load it with temporary extras:
//   - hosts overrides (pins persisted by the client)
//   - cloned proxies + local mixed listeners used to probe every candidate exit IP
//
// Extras never touch the profile file on disk; they only modify the in-memory
// RawConfig right before ParseRawConfig/hub.ApplyConfig.

type ExitIpCloneSpec struct {
	Name   string `json:"name"`
	Server string `json:"server"`
}

type ExitIpListenerSpec struct {
	Name  string `json:"name"`
	Port  int    `json:"port"`
	Proxy string `json:"proxy"`
}

type ExitIpProbeSpec struct {
	Node      string               `json:"node"`
	Clones    []ExitIpCloneSpec    `json:"clones"`
	Listeners []ExitIpListenerSpec `json:"listeners"`
}

type ExitIpExtras struct {
	// Hosts replaces the effective hosts map when present (null = keep profile hosts).
	Hosts *map[string]any `json:"hosts,omitempty"`
	// MergeHosts is merged into the effective hosts map (pins win over existing entries).
	// Used as a fallback when the Kotlin side could not read the existing hosts map.
	MergeHosts map[string]any `json:"mergeHosts,omitempty"`
	// Probe temporarily adds cloned proxies + local mixed listeners.
	Probe *ExitIpProbeSpec `json:"probe,omitempty"`
}

// deepCopyValue copies YAML-decoded config values (maps/slices) so cloned proxies never
// share nested structures with the original proxy map.
func deepCopyValue(value any) any {
	switch v := value.(type) {
	case map[string]any:
		copied := make(map[string]any, len(v))
		for key, item := range v {
			copied[key] = deepCopyValue(item)
		}
		return copied
	case []any:
		copied := make([]any, len(v))
		for index, item := range v {
			copied[index] = deepCopyValue(item)
		}
		return copied
	case []string:
		copied := make([]string, len(v))
		copy(copied, v)
		return copied
	default:
		return value
	}
}

type ExitIpMetaProxy struct {
	Name   string `json:"name"`
	Type   string `json:"type"`
	Server string `json:"server"`
}

type ExitIpMetaGroup struct {
	Name    string   `json:"name"`
	Type    string   `json:"type"`
	Members []string `json:"members"`
}

type ExitIpMeta struct {
	Hosts   map[string]any     `json:"hosts"`
	Proxies []ExitIpMetaProxy  `json:"proxies"`
	Groups  []ExitIpMetaGroup  `json:"groups"`
}

func exitIpString(value any) string {
	switch v := value.(type) {
	case nil:
		return ""
	case string:
		return v
	default:
		return fmt.Sprint(v)
	}
}

// ExitIpConfigMeta returns a JSON summary of the effective raw config
// (profile config.yaml + persist/session overrides): hosts map, proxy list
// (name/type/server only, no credentials) and proxy groups.
func ExitIpConfigMeta(profilePath string) (string, error) {
	rawCfg, err := UnmarshalAndPatch(profilePath)
	if err != nil {
		return "", err
	}

	meta := ExitIpMeta{
		Hosts:   map[string]any{},
		Proxies: make([]ExitIpMetaProxy, 0, len(rawCfg.Proxy)),
		Groups:  make([]ExitIpMetaGroup, 0, len(rawCfg.ProxyGroup)),
	}
	if rawCfg.Hosts != nil {
		meta.Hosts = rawCfg.Hosts
	}

	for _, item := range rawCfg.Proxy {
		if item == nil {
			continue
		}
		meta.Proxies = append(meta.Proxies, ExitIpMetaProxy{
			Name:   exitIpString(item["name"]),
			Type:   exitIpString(item["type"]),
			Server: exitIpString(item["server"]),
		})
	}

	for _, item := range rawCfg.ProxyGroup {
		if item == nil {
			continue
		}
		group := ExitIpMetaGroup{
			Name:    exitIpString(item["name"]),
			Type:    exitIpString(item["type"]),
			Members: make([]string, 0),
		}
		switch members := item["proxies"].(type) {
		case []any:
			for _, member := range members {
				if name, ok := member.(string); ok {
					group.Members = append(group.Members, name)
				}
			}
		case []string:
			group.Members = append(group.Members, members...)
		}
		meta.Groups = append(meta.Groups, group)
	}

	out, err := json.Marshal(meta)
	if err != nil {
		return "", err
	}

	return string(out), nil
}

func applyExitIpProbe(rawCfg *config.RawConfig, spec *ExitIpProbeSpec) error {
	if spec.Node == "" {
		return errors.New("probe node is empty")
	}
	if len(spec.Clones) != len(spec.Listeners) {
		return errors.New("probe clones/listeners count mismatch")
	}

	var original map[string]any
	for _, item := range rawCfg.Proxy {
		if item != nil && exitIpString(item["name"]) == spec.Node {
			original = item
			break
		}
	}
	if original == nil {
		return fmt.Errorf("probe node not found in config: %s", spec.Node)
	}

	existingListeners := make(map[string]struct{}, len(rawCfg.Listeners))
	for _, item := range rawCfg.Listeners {
		if item == nil {
			continue
		}
		existingListeners[exitIpString(item["name"])] = struct{}{}
	}

	clones := make([]map[string]any, 0, len(spec.Clones))
	listeners := make([]map[string]any, 0, len(spec.Listeners))
	cloneNames := make(map[string]struct{}, len(spec.Clones))
	for index, cloneSpec := range spec.Clones {
		if cloneSpec.Name == "" || cloneSpec.Server == "" {
			return fmt.Errorf("invalid clone spec at %d", index)
		}
		if _, exists := cloneNames[cloneSpec.Name]; exists {
			return fmt.Errorf("duplicate clone name: %s", cloneSpec.Name)
		}
		cloneNames[cloneSpec.Name] = struct{}{}

		clone := deepCopyValue(original).(map[string]any)
		clone["name"] = cloneSpec.Name
		clone["server"] = cloneSpec.Server
		clones = append(clones, clone)

		listenerSpec := spec.Listeners[index]
		if listenerSpec.Name == "" {
			return fmt.Errorf("invalid listener spec at %d", index)
		}
		if _, exists := existingListeners[listenerSpec.Name]; exists {
			return fmt.Errorf("listener name collision: %s", listenerSpec.Name)
		}
		if listenerSpec.Port <= 0 || listenerSpec.Port > 65535 {
			return fmt.Errorf("invalid listener port: %d", listenerSpec.Port)
		}
		proxyName := listenerSpec.Proxy
		if proxyName == "" {
			proxyName = cloneSpec.Name
		}
		if _, exists := cloneNames[proxyName]; !exists {
			return fmt.Errorf("listener proxy is not a clone: %s", proxyName)
		}

		listeners = append(listeners, map[string]any{
			"name":   listenerSpec.Name,
			"type":   "mixed",
			"listen": "127.0.0.1",
			"port":   listenerSpec.Port,
			"proxy":  proxyName,
		})
	}

	rawCfg.Proxy = append(clones, rawCfg.Proxy...)
	rawCfg.Listeners = append(rawCfg.Listeners, listeners...)

	return nil
}

// LoadWithExtras behaves like Load() but applies in-memory extras before
// ParseRawConfig + hub.ApplyConfig.
func LoadWithExtras(profilePath string, extrasJson string) error {
	rawCfg, err := UnmarshalAndPatch(profilePath)
	if err != nil {
		log.Errorln("LoadWithExtras %s: %s", profilePath, err.Error())
		return err
	}

	if extrasJson != "" {
		var extras ExitIpExtras
		if err := json.Unmarshal([]byte(extrasJson), &extras); err != nil {
			return fmt.Errorf("invalid exit-ip extras: %w", err)
		}
		if extras.Hosts != nil {
			rawCfg.Hosts = *extras.Hosts
		}
		if len(extras.MergeHosts) > 0 {
			if rawCfg.Hosts == nil {
				rawCfg.Hosts = map[string]any{}
			}
			for host, ip := range extras.MergeHosts {
				rawCfg.Hosts[host] = ip
			}
		}
		if extras.Probe != nil {
			if err := applyExitIpProbe(rawCfg, extras.Probe); err != nil {
				return err
			}
		}
	}

	cfg, err := Parse(rawCfg)
	if err != nil {
		log.Errorln("LoadWithExtras %s: %s", profilePath, err.Error())
		return err
	}

	hub.ApplyConfig(cfg)

	app.ApplySubtitlePattern(rawCfg.ClashForAndroid.UiSubtitlePattern)

	runtime.GC()

	return nil
}
