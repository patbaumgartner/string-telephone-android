#!/usr/bin/env node
/** Focused regressions for contacts typography, image viewing, and honest visual fixtures. */
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

const root = process.cwd();
const read = (path) => readFileSync(join(root, path), 'utf8');
const contacts = read('app/src/main/kotlin/com/patbaumgartner/android/stringtelephone/ui/ContactsScreen.kt');
const chat = read('app/src/main/kotlin/com/patbaumgartner/android/stringtelephone/ui/ChatScreen.kt');
const remote = read('app/src/main/kotlin/com/patbaumgartner/android/stringtelephone/ui/RemoteImage.kt');
<<<<<<< HEAD
const routes = read('app/src/test/kotlin/com/patbaumgartner/android/stringtelephone/ui/ScreenshotActivity.kt');
const screenshots = read('app/src/test/kotlin/com/patbaumgartner/android/stringtelephone/ui/ScreenshotTest.kt');
const assertions = [];
const check = (condition, label) => assertions.push([Boolean(condition), label]);

const timestampBlock = contacts.slice(
  contacts.indexOf('previewTimestamp(preview.sentAtEpochMs)'),
  contacts.indexOf('previewTimestamp(preview.sentAtEpochMs)') + 300,
);
check(timestampBlock.includes('typography.bodyMedium'), 'contacts timestamps share the preview bodyMedium style');
check(!timestampBlock.includes('typography.labelMedium'), 'contacts timestamps do not shrink to labelMedium');
const imageBubble = chat.slice(chat.indexOf('internal fun ImageBubbleContent'), chat.indexOf('internal fun FullScreenImageViewer'));
check(imageBubble.includes('.size(width = 220.dp, height = 180.dp)'), 'image thumbnail has a deliberate bounded size');
check(imageBubble.includes('.clip(RoundedCornerShape(16.dp))'), 'image thumbnail has rounded clipping');
check(imageBubble.includes('Modifier.align(Alignment.End).padding(start = 6.dp'), 'image metadata wraps without stretching the bubble');
check(!imageBubble.includes('Modifier.fillMaxWidth().padding(start = 6.dp'), 'image metadata no longer forces maximum bubble width');
check(chat.includes('usePlatformDefaultWidth = false') && chat.includes('decorFitsSystemWindows = false'), 'image viewer is edge-to-edge');
check(chat.includes('.statusBarsPadding()') && chat.includes('cd_close_image_viewer'), 'image viewer close control is safe and accessible');
check(remote.includes('contentDescription: String? = null'), 'remote images expose content descriptions');
check(remote.includes('CircularProgressIndicator') && remote.includes('image_loading'), 'remote image loading is visible');
check(remote.includes('image_load_failed') && remote.includes('MaterialTheme.colorScheme.error'), 'remote image failures are visible');
||||||| 1ce9b15
=======
const theme = read('app/src/main/kotlin/com/patbaumgartner/android/stringtelephone/ui/theme/Theme.kt');
const routes = read('app/src/test/kotlin/com/patbaumgartner/android/stringtelephone/ui/ScreenshotActivity.kt');
const screenshots = read('app/src/test/kotlin/com/patbaumgartner/android/stringtelephone/ui/ScreenshotTest.kt');
const assertions = [];
const check = (condition, label) => assertions.push([Boolean(condition), label]);

const timestampBlock = contacts.slice(
  contacts.indexOf('previewTimestamp(preview.sentAtEpochMs)'),
  contacts.indexOf('previewTimestamp(preview.sentAtEpochMs)') + 300,
);
check(timestampBlock.includes('typography.bodyMedium'), 'contacts timestamps share the preview bodyMedium style');
check(!timestampBlock.includes('typography.labelMedium'), 'contacts timestamps do not shrink to labelMedium');
const imageBubble = chat.slice(chat.indexOf('internal fun ImageBubbleContent'), chat.indexOf('internal fun FullScreenImageViewer'));
check(imageBubble.includes('.size(width = 220.dp, height = 180.dp)'), 'image thumbnail has a deliberate bounded size');
check(imageBubble.includes('.clip(RoundedCornerShape(16.dp))'), 'image thumbnail has rounded clipping');
check(imageBubble.includes('Modifier.align(Alignment.End).padding(start = 6.dp'), 'image metadata wraps without stretching the bubble');
check(!imageBubble.includes('Modifier.fillMaxWidth().padding(start = 6.dp'), 'image metadata no longer forces maximum bubble width');
check(chat.includes('usePlatformDefaultWidth = false') && chat.includes('decorFitsSystemWindows = false'), 'image viewer is edge-to-edge');
check(chat.includes('.statusBarsPadding()') && chat.includes('cd_close_image_viewer'), 'image viewer close control is safe and accessible');
check(remote.includes('contentDescription: String? = null'), 'remote images expose content descriptions');
check(remote.includes('CircularProgressIndicator') && remote.includes('image_loading'), 'remote image loading is visible');
check(remote.includes('image_load_failed') && remote.includes('MaterialTheme.colorScheme.error'), 'remote image failures are visible');
check(remote.includes('reloadKey') && remote.includes('R.string.retry'), 'failed images can be retried without leaving the screen');

const TYPE_SLOTS = [
  'displayLarge', 'displayMedium', 'displaySmall',
  'headlineLarge', 'headlineMedium', 'headlineSmall',
  'titleLarge', 'titleMedium', 'titleSmall',
  'bodyLarge', 'bodyMedium', 'bodySmall',
  'labelLarge', 'labelMedium', 'labelSmall',
];
for (const slot of TYPE_SLOTS) {
  check(new RegExp(`\\b${slot} = TextStyle\\(`).test(theme), `typography defines ${slot} in the bundled family`);
}
check(chat.includes('rememberTransformableState') && chat.includes('MAX_IMAGE_ZOOM'), 'image viewer supports pinch zoom');
check(chat.includes('image_viewer_reset_zoom') && chat.includes('statusBarsPadding'), 'image viewer has safe reset and close controls');
>>>>>>> fix/string-ui-polish

const honestRoutes = (source) =>
  source.includes('ScreenshotRoute.CONTACTS_PREVIEWS.ordinal -> ContactsScreen(viewModel)') &&
  source.includes('ScreenshotRoute.CHAT_IMAGE_VIEWER.ordinal -> FullScreenImageViewer(');
check(honestRoutes(routes), 'preview and image-viewer routes render their named screens');
check(!honestRoutes(routes.replace('ScreenshotRoute.CONTACTS_PREVIEWS.ordinal -> ContactsScreen(viewModel)', '')), 'positive control: deleting the preview route fails the route check');
check(screenshots.includes('capture("24-chat-image-viewer"') && screenshots.includes('capture("dark-chat-image-viewer"'), 'viewer screenshots cover light and dark themes');
check(screenshots.includes('capture("23-group-chat-media", ScreenshotRoute.GROUP_CHAT_MEDIA, waitForImage = true)'), 'group media screenshot waits for real image content');
for (const file of ['24-chat-image-viewer.png', 'dark-chat-image-viewer.png', '18-contacts-previews.png']) {
  check(existsSync(join(root, 'docs/screenshots', file)), `${file} is committed`);
}
if (existsSync(join(root, 'docs/screenshots/18-contacts-previews.png')) && existsSync(join(root, 'docs/screenshots/05-settings.png'))) {
  check(!readFileSync(join(root, 'docs/screenshots/18-contacts-previews.png')).equals(readFileSync(join(root, 'docs/screenshots/05-settings.png'))), 'contacts preview is not a duplicate Settings screenshot');
}

const failures = assertions.filter(([condition]) => !condition);
for (const [, label] of failures) console.error(`FAIL: ${label}`);
if (failures.length > 0) process.exit(1);
console.log('UI_POLISH_STATIC_OK');
