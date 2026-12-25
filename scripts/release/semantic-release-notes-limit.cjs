// The limit GitHub puts on the body of a release.
//
// https://docs.github.com/rest/releases/releases#create-a-release
const BODY_LIMIT = 125000;

// The body this plugin writes. It is below the limit of GitHub, and the room
// that is left is the room the marker takes: a body that is cut at the limit
// exactly has no place for the sentence that says the notes were cut.
const SAFE_LIMIT = 120000;

// What the cut body says in place of the notes it does not carry. The whole
// list of the commits of a release is in the compare link, and that link is
// the first line of the notes — so the link is never what the cut removes.
const MARKER =
  "\n\n_The list of the commits of this release is longer than the body GitHub accepts for a release; the whole list is in the compare link above._\n";

// The notes, cut at a line boundary so that the body never ends in half a
// line of markdown.
function truncate(notes, limit) {
  const cut = notes.slice(0, limit);
  const boundary = cut.lastIndexOf("\n");
  return `${cut.slice(0, boundary)}${MARKER}`;
}

// The plugin that writes the notes of a release.
//
// semantic-release reads every commit since the last release and writes them
// all into the body of the draft. A release that carries thousands of commits
// therefore writes a body that GitHub refuses: the publication fails with
// "body is too long", and a failure there leaves no draft — so the release
// that waits for the draft waits for nothing.
//
// The body is cut here, and only here. The notes themselves are not touched:
// the commits are still analysed, still counted, and still listed, and the
// cut is stated in the body so that a reader knows the list is shorter than
// the release.
//
// The cut is a `generateNotes` step, and not a `prepare` step, because the
// body of a release is exactly what this step returns. semantic-release hands
// every plugin a COPY of the context (`@semantic-release/core`, in
// `plugins/normalize.js`), so a step that changes `context.nextRelease.notes`
// changes its own copy and nothing else: the cut is lost, and the body
// reaches GitHub whole. A `prepare` step is skipped in a dry run as well,
// and a dry run is where the cut has to be proved.
//
// The notes are the ones the standard generator writes: this plugin is the
// only `generateNotes` step of the configuration, so the notes are written
// once — two `generateNotes` steps are joined together, and the standard
// generator alongside this one would write the notes twice.
//
// semantic-release calls a step of a plugin as `step(pluginConfig, context)`:
// the context is the SECOND argument, and the first one is the configuration
// of the plugin. A plugin that reads the context from the first argument reads
// the configuration instead, and does nothing at all — silently, because a
// plugin that does nothing is a plugin that is not there. A plugin that
// writes the body of a release is not allowed to be silent about it: it says
// what is wrong and stops the release.
module.exports = {
  async generateNotes(pluginConfig, context) {
    if (!context || !context.nextRelease || !Array.isArray(context.commits)) {
      throw new Error(
        "The release notes limit plugin is called the way semantic-release calls a step of a plugin: step(pluginConfig, context). The context is the SECOND argument, and it is missing here."
      );
    }

    const { generateNotes } = await import("@semantic-release/release-notes-generator");
    const notes = await generateNotes(pluginConfig, context);
    if (notes.length <= SAFE_LIMIT) {
      return notes;
    }

    const body = truncate(notes, SAFE_LIMIT);
    if (context.logger) {
      context.logger.warn(
        `The notes of ${context.nextRelease.gitTag} are longer than the body GitHub accepts (${BODY_LIMIT} characters); the body was cut and says so.`
      );
    }
    return body;
  },
};

module.exports.BODY_LIMIT = BODY_LIMIT;
module.exports.SAFE_LIMIT = SAFE_LIMIT;
module.exports.truncate = truncate;
