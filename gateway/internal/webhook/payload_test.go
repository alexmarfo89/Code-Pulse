package webhook

import (
	"errors"
	"testing"
)

const goDiff = `diff --git a/internal/svc/handler.go b/internal/svc/handler.go
--- a/internal/svc/handler.go
+++ b/internal/svc/handler.go
@@ -1,3 +1,4 @@
 package svc
+var cache = map[string]string{}
`

func TestNormaliseGitHubEvent(t *testing.T) {
	body := []byte(`{
      "action": "opened",
      "repository": {"full_name": "acme/api"},
      "pull_request": {"id": 42424242, "number": 17, "title": "add cache"},
      "diff_text": ` + jsonString(goDiff) + `
    }`)

	got, err := Normalise(body)
	if err != nil {
		t.Fatalf("Normalise() error: %v", err)
	}
	if got.Repo != "acme/api" {
		t.Errorf("Repo = %q, want acme/api", got.Repo)
	}
	if got.GithubPRID != 42424242 {
		t.Errorf("GithubPRID = %d, want 42424242", got.GithubPRID)
	}
	if got.Language != "go" {
		t.Errorf("Language = %q, want go (inferred from the diff)", got.Language)
	}
}

func TestNormaliseFallsBackToPullRequestNumber(t *testing.T) {
	body := []byte(`{
      "action": "synchronize",
      "repository": {"full_name": "acme/api"},
      "pull_request": {"number": 17},
      "diff_text": ` + jsonString(goDiff) + `
    }`)

	got, err := Normalise(body)
	if err != nil {
		t.Fatalf("Normalise() error: %v", err)
	}
	if got.GithubPRID != 17 {
		t.Errorf("GithubPRID = %d, want 17", got.GithubPRID)
	}
}

func TestNormaliseHonoursExplicitLanguage(t *testing.T) {
	body := []byte(`{
      "action": "opened",
      "repository": {"full_name": "acme/api"},
      "pull_request": {"id": 1},
      "language": "kotlin",
      "diff_text": ` + jsonString(goDiff) + `
    }`)

	got, err := Normalise(body)
	if err != nil {
		t.Fatalf("Normalise() error: %v", err)
	}
	if got.Language != "kotlin" {
		t.Errorf("Language = %q, want kotlin", got.Language)
	}
}

func TestNormaliseSkipsNonAnalysableActions(t *testing.T) {
	for _, action := range []string{"closed", "labeled", "assigned", "converted_to_draft"} {
		t.Run(action, func(t *testing.T) {
			body := []byte(`{
              "action": "` + action + `",
              "repository": {"full_name": "acme/api"},
              "pull_request": {"id": 1},
              "diff_text": "x"
            }`)

			_, err := Normalise(body)
			var skip ErrNotAnalysable
			if !errors.As(err, &skip) {
				t.Fatalf("Normalise() error = %v, want ErrNotAnalysable", err)
			}
		})
	}
}

func TestNormaliseRejectsIncompletePayloads(t *testing.T) {
	tests := map[string]string{
		"malformed json": `{`,
		"no repository":  `{"action":"opened","pull_request":{"id":1},"diff_text":"x"}`,
		"no pr id":       `{"action":"opened","repository":{"full_name":"a/b"},"diff_text":"x"}`,
		"empty diff":     `{"action":"opened","repository":{"full_name":"a/b"},"pull_request":{"id":1},"diff_text":"   "}`,
	}

	for name, body := range tests {
		t.Run(name, func(t *testing.T) {
			if _, err := Normalise([]byte(body)); err == nil {
				t.Fatal("Normalise() accepted an incomplete payload")
			}
		})
	}
}

func TestDetectLanguage(t *testing.T) {
	tests := []struct {
		name string
		diff string
		want string
	}{
		{"go", goDiff, "go"},
		{"python", "+++ b/app/main.py\n+import os\n", "python"},
		{"typescript", "+++ b/src/App.tsx\n+export {}\n", "typescript"},
		{"unknown extension", "+++ b/data/blob.bin\n", "unknown"},
		{"ignores deletions", "+++ /dev/null\n", "unknown"},
		{
			name: "picks the dominant language",
			diff: "+++ b/a.java\n+++ b/b.java\n+++ b/c.py\n",
			want: "java",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			if got := DetectLanguage(tc.diff); got != tc.want {
				t.Fatalf("DetectLanguage() = %q, want %q", got, tc.want)
			}
		})
	}
}

// jsonString quotes a Go string as a JSON literal for use in test fixtures.
func jsonString(s string) string {
	out := []byte{'"'}
	for _, r := range s {
		switch r {
		case '"':
			out = append(out, '\\', '"')
		case '\\':
			out = append(out, '\\', '\\')
		case '\n':
			out = append(out, '\\', 'n')
		case '\t':
			out = append(out, '\\', 't')
		default:
			out = append(out, string(r)...)
		}
	}
	return string(append(out, '"'))
}
