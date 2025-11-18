package webhook

import (
	"encoding/json"
	"fmt"
	"path"
	"strings"
)

// Actions that produce new code worth analysing. Everything else (labelled,
// assigned, closed, ...) is acknowledged and dropped.
var analysableActions = map[string]bool{
	"opened":             true,
	"reopened":           true,
	"synchronize":        true,
	"ready_for_review":   true,
	"edited":             false,
	"closed":             false,
	"labeled":            false,
	"unlabeled":          false,
	"assigned":           false,
	"review_requested":   false,
	"converted_to_draft": false,
}

// PrEventRequest is the normalised contract the orchestrator consumes at
// POST /api/pr-events.
type PrEventRequest struct {
	GithubPRID int64  `json:"github_pr_id"`
	Repo       string `json:"repo"`
	DiffText   string `json:"diff_text"`
	Language   string `json:"language"`
}

// Event is the subset of GitHub's pull_request webhook we care about.
//
// diff_text is a CodePulse extension: GitHub's payload references the diff by
// URL rather than embedding it, so the forwarder that fronts GitHub (and the
// seed script) inlines the unified diff before delivery.
type Event struct {
	Action     string `json:"action"`
	Repository struct {
		FullName string `json:"full_name"`
	} `json:"repository"`
	PullRequest struct {
		ID      int64  `json:"id"`
		Number  int64  `json:"number"`
		Title   string `json:"title"`
		DiffURL string `json:"diff_url"`
	} `json:"pull_request"`
	DiffText string `json:"diff_text"`
	Language string `json:"language"`
}

// ErrNotAnalysable signals a well-formed delivery that needs no analysis.
type ErrNotAnalysable struct{ Action string }

func (e ErrNotAnalysable) Error() string {
	return fmt.Sprintf("webhook: action %q does not require analysis", e.Action)
}

// Normalise converts a raw GitHub delivery into the orchestrator's contract.
func Normalise(body []byte) (PrEventRequest, error) {
	var ev Event
	if err := json.Unmarshal(body, &ev); err != nil {
		return PrEventRequest{}, fmt.Errorf("webhook: malformed JSON payload: %w", err)
	}

	if ev.Action != "" && !analysableActions[ev.Action] {
		return PrEventRequest{}, ErrNotAnalysable{Action: ev.Action}
	}

	repo := strings.TrimSpace(ev.Repository.FullName)
	if repo == "" {
		return PrEventRequest{}, fmt.Errorf("webhook: repository.full_name is required")
	}

	prID := ev.PullRequest.ID
	if prID == 0 {
		prID = ev.PullRequest.Number
	}
	if prID == 0 {
		return PrEventRequest{}, fmt.Errorf("webhook: pull_request.id is required")
	}

	diff := ev.DiffText
	if strings.TrimSpace(diff) == "" {
		return PrEventRequest{}, fmt.Errorf("webhook: diff_text is empty for %s#%d", repo, prID)
	}

	language := ev.Language
	if language == "" {
		language = DetectLanguage(diff)
	}

	return PrEventRequest{
		GithubPRID: prID,
		Repo:       repo,
		DiffText:   diff,
		Language:   language,
	}, nil
}

// extensionLanguage maps a file suffix to the language identifier understood
// by the ML service and the static analysers.
var extensionLanguage = map[string]string{
	".java": "java", ".kt": "kotlin", ".scala": "scala",
	".go": "go", ".py": "python", ".rb": "ruby",
	".js": "javascript", ".jsx": "javascript", ".mjs": "javascript",
	".ts": "typescript", ".tsx": "typescript",
	".c": "c", ".h": "c", ".cc": "cpp", ".cpp": "cpp", ".hpp": "cpp",
	".cs": "csharp", ".rs": "rust", ".php": "php", ".swift": "swift",
	".sql": "sql", ".sh": "shell", ".yaml": "yaml", ".yml": "yaml",
}

// DetectLanguage picks the dominant language of a unified diff by counting the
// touched files per extension.
func DetectLanguage(diff string) string {
	counts := map[string]int{}

	for _, line := range strings.Split(diff, "\n") {
		if !strings.HasPrefix(line, "+++ ") {
			continue
		}
		target := strings.TrimSpace(strings.TrimPrefix(line, "+++ "))
		target = strings.TrimPrefix(target, "b/")
		if target == "/dev/null" {
			continue
		}
		if lang, ok := extensionLanguage[strings.ToLower(path.Ext(target))]; ok {
			counts[lang]++
		}
	}

	best, bestCount := "unknown", 0
	for lang, n := range counts {
		// Ties break alphabetically so detection is deterministic.
		if n > bestCount || (n == bestCount && lang < best) {
			best, bestCount = lang, n
		}
	}
	return best
}
