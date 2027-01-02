// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.RecoverableSecurityException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import io.github.kvelzer.mpvtv.core.*;
import java.io.File;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Library UI; storage and decoder work is bounded and runs outside the main thread. */
public final class MainActivity extends Activity {
    private static final int PICK_MEDIA=10, PICK_ROOT=11, PICK_COPY=12, PICK_MOVE=13, PICK_FOLDER_COPY=14, PICK_FOLDER_MOVE=15, ACCESS_REQUEST=20, WRITE_REQUEST=21;
    private static final Object FILE_ACTION_LOCK=DirectoryMutationGuard.FILE_ACTION_LOCK;
    private final ThreadPoolExecutor workers = createLibraryWorkers();
    private static ThreadPoolExecutor createLibraryWorkers() {
        final AtomicInteger seq = new AtomicInteger(1);
        ThreadPoolExecutor exec = new ThreadPoolExecutor(2, 2, 15L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(16), new ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "mpvtv-library-worker-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }
    private MediaRepository repository;
    private PlaybackStateStore states;
    private SharedPreferences preferences;
    private ThumbnailRepository thumbnails;
    private MetadataRepository metadata;
    private Cancellation propertiesRequest;
    private AlertDialog propertiesDialog;
    private MetadataSortScope<MediaItem> sortMetadata;
    private boolean sortNeedsFrameRate;
    private Cancellation scan;
    private Future<?> scanTask;
    private FrameLayout rootContainer, menuOverlay;
    private ScrollView menuScroll;
    private LinearLayout mainContent, toolbar, searchBar, menuList;
    private final ArrayList<TextView> menuRowPool = new ArrayList<>();
    private boolean menuOpen;
    private int mainContentImportantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO;
    private View menuPreviousFocus;
    private TextView menuFirstFocusable;
    private Row menuTemporaryRow;
    private IconView navigateUp, lastButton;
    private ListView list;
    private GridView grid;
    private TextView title, notice;
    private AutoCompleteTextView search;
    private boolean searchExpanded;
    private final ArrayList<MediaItem> media = new ArrayList<>();
    private DocumentFolders documentFolders = DocumentFolders.empty();
    private final ArrayList<Row> rows = new ArrayList<>();
    private final Set<Uri> selected = new HashSet<>();
    private final Set<String> selectedFolders = new HashSet<>();
    private boolean selectionMode;
    private final Set<Cancellation> thumbnailRequests = new HashSet<>();
    private final Map<Uri, PlaybackStateStore.MarkerState> rowMarkers = new HashMap<>();
    private Set<String> renderFields = Collections.emptySet();
    private int renderNewBadgeDays = 7;
    private long renderNowMs;
    private boolean renderGrid;
    private int renderTextPrimary, renderTextSecondary;
    private final ArrayList<String> folderTrail = new ArrayList<>();
    private LibrarySortSettings sorting;
    private MediaItem lastPlayedItem;
    private long lastPlayedThreshold = Long.MIN_VALUE;
    private final ArrayList<MediaItem> pendingSources = new ArrayList<>();
    private String folder, query = "", libraryWarning = "";
    private boolean destroyed, loading, directoryReady, directoryBusy, appliedDarkTheme, appliedTvMode;
    private String lastFocusedRowKey;
    private int focusGeneration;
    private final java.util.concurrent.ExecutorService propertiesExecutor = createPropertiesExecutor();
    private static java.util.concurrent.ExecutorService createPropertiesExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(), r -> {
                Thread t = new Thread(r, "mpvtv-properties");
                t.setDaemon(true);
                return t;
            });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }
    private FolderRecoveryCoordinator.Snapshot folderRecovery;
    private long navigationGeneration;
    private boolean activityStopped = true, thumbnailsDetached;
    private Cancellation fileTransfer;
    private AlertDialog fileTransferDialog;
    private String pendingFolderSource;
    private boolean pendingFolderMove;
    private Cancellation folderDeletion;
    private AlertDialog folderDeleteDialog;
    private long folderDeleteGeneration;
    private FileAction protectedRetry;
    private final ArrayDeque<PermissionTask> permissionTasks = new ArrayDeque<>();
    private static final class PermissionTask {
        final MediaItem item; final Exception error; final FileAction retry;
        PermissionTask(MediaItem item, Exception error, FileAction retry) { this.item=item; this.error=error; this.retry=retry; }
    }
    private final RowAdapter adapter = new RowAdapter();
    private static final class Row {
        final String title, info, folder; final MediaItem item;
        Row(String title, String info, String folder, MediaItem item) { this.title=title; this.info=info; this.folder=folder; this.item=item; }
    }
    @Override public void onCreate(Bundle saved) {
        appliedDarkTheme = Ui.applyAppTheme(this);
        super.onCreate(saved);
        // When launched via the TV/phone launcher while an existing task is
        // already open (e.g. PlayerActivity -> SettingsActivity after opening
        // a stream from Stremio), resume the existing top activity instead of
        // stacking a fresh MainActivity on top of it.
        Intent launchIntent = getIntent();
        if (!isTaskRoot() && launchIntent != null
            && Intent.ACTION_MAIN.equals(launchIntent.getAction())
            && (launchIntent.hasCategory(Intent.CATEGORY_LAUNCHER)
                || launchIntent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER))) {
            finish();
            return;
        }
        io.github.kvelzer.mpvtv.player.CertificateBundle.warmAsync(this);
        repository = new MediaRepository(this); states = new PlaybackStateStore(this); preferences = states.preferences(); thumbnails = ThumbnailRepository.get(this,new io.github.kvelzer.mpvtv.player.SourceThumbnailDecoder(this));
        final android.content.Context metadataContext=getApplicationContext();
        metadata=MetadataRepository.get(this,(item,cancel)->io.github.kvelzer.mpvtv.player.MpvEngine.readMetadata(metadataContext,item,cancel));
        sortMetadata=new MetadataSortScope<>((item,token,result)->{if(sortNeedsFrameRate)metadata.requestWithFrameRate(item,token,result::loaded);else metadata.request(item,token,result::loaded);});
        sorting = new LibrarySortSettings(preferences);
        navigationGeneration=readNavigationGeneration();
        if (saved != null && saved.getLong("directory_navigation_generation",0)==navigationGeneration) {
            lastFocusedRowKey = saved.getString("focused_row");
            folder = saved.getString("folder"); query = saved.getString("query", "");
            ArrayList<String> trail = saved.getStringArrayList("folder_trail"); if (trail != null) folderTrail.addAll(trail);
            ArrayList<String> selection = saved.getStringArrayList("selected"); if (selection != null) for (String value : selection) selected.add(Uri.parse(value));
            ArrayList<String> folders=saved.getStringArrayList("selected_folders");if(folders!=null)selectedFolders.addAll(folders);
            selectionMode=saved.getBoolean("selection_active",!selected.isEmpty()||!selectedFolders.isEmpty());
            ArrayList<Bundle> pending=saved.getParcelableArrayList("pending_media");
            if(pending!=null)for(Bundle data:pending)pendingSources.add(MediaItem.fromBundle(data));
            else {
                ArrayList<String> legacy=saved.getStringArrayList("pending_sources");
                if(legacy!=null)for(String value:legacy)pendingSources.add(new MediaItem(Uri.parse(value),null,null,null,0,0,0,0,0,null));
            }
            pendingFolderSource=saved.getString("pending_folder_source");
            pendingFolderMove=saved.getBoolean("pending_folder_move",false);
        }
        buildUi();
        if(saved!=null && saved.getBoolean("search_expanded",false)){openSearch();search.setText(saved.getString("search_draft",""),false);}
        requestAccess();
    }
    @Override public void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putLong("directory_navigation_generation",navigationGeneration); out.putString("folder", folder); out.putString("query", query);
        out.putBoolean("search_expanded",searchExpanded);if(searchExpanded)out.putString("search_draft",search.getText().toString());
        out.putStringArrayList("folder_trail", new ArrayList<>(folderTrail));
        out.putString("focused_row", focusedRowKey());
        ArrayList<Bundle> pending=new ArrayList<>();for(MediaItem item:pendingSources)pending.add(item.toBundle());out.putParcelableArrayList("pending_media",pending);
        out.putString("pending_folder_source",pendingFolderSource);out.putBoolean("pending_folder_move",pendingFolderMove);
        ArrayList<String> selection = new ArrayList<>(); for (Uri uri : selected) selection.add(uri.toString()); out.putStringArrayList("selected", selection);
        out.putStringArrayList("selected_folders",new ArrayList<>(selectedFolders));out.putBoolean("selection_active",selectionMode);
    }
    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        rootContainer = root;
        setContentView(root);
        LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL); layout.setBackgroundColor(Ui.bgColor(this));
        mainContent = layout;
        boolean tv = appliedTvMode = Ui.isTelevision(this);
        if (tv) layout.setPadding(Ui.tvOverscanH(this), Ui.tvOverscanV(this), Ui.tvOverscanH(this), Ui.tvOverscanV(this));
        root.addView(layout, new FrameLayout.LayoutParams(-1, -1));
        Ui.applySystemBarInsets(layout, true, true, true);
        toolbar = new LinearLayout(this); toolbar.setGravity(Gravity.CENTER_VERTICAL); toolbar.setBackgroundColor(Ui.barColor(this));
        layout.addView(toolbar, new LinearLayout.LayoutParams(-1, Ui.dp(this,56)));
        navigateUp=new IconView(this,"Back",Ui.iconColor(this));navigateUp.setContentDescription("Navigate up");navigateUp.setVisibility(View.GONE);
        toolbar.addView(navigateUp,new LinearLayout.LayoutParams(Ui.dp(this,48),-1));navigateUp.setOnClickListener(v->onBackPressed());
        title = Ui.text(this, getString(R.string.app_name), 20, Ui.iconColor(this)); title.setPadding(Ui.dp(this,16),0,0,0); title.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.addView(title, new LinearLayout.LayoutParams(0,-1,1)); title.setOnClickListener(v -> { if(selectionMode)return;folder=null; folderTrail.clear(); clearSelection(); render(); });
        icon("Search", v -> openSearch());
        icon("Grid", v -> { preferences.edit().putBoolean("grid", !states.grid()).apply(); render(); }); icon("More", this::menu);
        searchBar=new LinearLayout(this);searchBar.setGravity(Gravity.CENTER_VERTICAL);searchBar.setBackgroundColor(Ui.barColor(this));
        searchBar.setVisibility(View.GONE);layout.addView(searchBar,new LinearLayout.LayoutParams(-1,Ui.dp(this,56)));
        IconView back=new IconView(this,"Back",Ui.iconColor(this));back.setContentDescription("Done");searchBar.addView(back,new LinearLayout.LayoutParams(Ui.dp(this,48),-1));back.setOnClickListener(v->closeSearch());
        search=new AutoCompleteTextView(this){@Override public boolean enoughToFilter(){return true;}};
        search.setSingleLine(true);search.setHint("Search media files");search.setTextSize(18);search.setTextColor(Ui.textPrimary(this));search.setHintTextColor(Ui.textSecondary(this));search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchBar.addView(search,new LinearLayout.LayoutParams(0,-1,1));
        IconView clear=new IconView(this,"Close",Ui.iconColor(this));clear.setContentDescription("Clear query");searchBar.addView(clear,new LinearLayout.LayoutParams(Ui.dp(this,48),-1));
        clear.setOnClickListener(v->{if(search.length()==0)closeSearch();else{search.setText("");search.requestFocus();}});
        search.setOnEditorActionListener((view,action,event)->{
            if(event==null || event.getKeyCode()==android.view.KeyEvent.KEYCODE_ENTER && event.getAction()==android.view.KeyEvent.ACTION_DOWN){submitSearch(search.getText().toString());return true;}
            return false;
        });
        search.setOnItemClickListener((parent,view,position,id)->submitSearch(String.valueOf(parent.getItemAtPosition(position))));
        search.setOnClickListener(v->showSearchSuggestions());
        notice = Ui.text(this, "Loading videos…", 14, Ui.textSecondary(this)); notice.setGravity(Gravity.CENTER); notice.setPadding(Ui.dp(this,20),Ui.dp(this,12),Ui.dp(this,20),Ui.dp(this,12));
        layout.addView(notice, new LinearLayout.LayoutParams(-1,-2));
        FrameLayout content = new FrameLayout(this); layout.addView(content, new LinearLayout.LayoutParams(-1,0,1));
        int fabBottomPad = Ui.dp(this, 72);
        list = new ListView(this); list.setItemsCanFocus(true); list.setDividerHeight(0); list.setSelector(android.R.color.transparent); list.setClipToPadding(false); list.setPadding(0, 0, 0, fabBottomPad); list.setAdapter(adapter); content.addView(list, new FrameLayout.LayoutParams(-1,-1));
        grid = new GridView(this); grid.setNumColumns(tv ? 4 : 2); grid.setVerticalSpacing(Ui.dp(this,8)); grid.setClipToPadding(false); grid.setPadding(0, 0, 0, fabBottomPad);
        if (tv) {
            grid.setSelector(Ui.focusDrawable(this, 6, 0x00000000));
            grid.setDrawSelectorOnTop(true);
        } else {
            grid.setSelector(android.R.color.transparent);
        }
        grid.setAdapter(adapter); grid.setVisibility(View.GONE); content.addView(grid, new FrameLayout.LayoutParams(-1,-1));
        IconView last = new IconView(this, "Play", Color.WHITE); lastButton = last;
        last.setBackground(Ui.pillFocusDrawable(this, 24, 0xff5b21b6, 0xffa78bfa));
        last.setContentDescription("Play last video; long press for history");
        last.setVisibility(preferences.getBoolean("library_show_fab", true) ? View.VISIBLE : View.GONE);
        FrameLayout.LayoutParams lastParams = new FrameLayout.LayoutParams(Ui.dp(this,48),Ui.dp(this,48),Gravity.BOTTOM|Gravity.END); lastParams.setMargins(0,0,Ui.dp(this,16),Ui.dp(this,16)); content.addView(last,lastParams);
        last.setOnClickListener(v -> playLast()); last.setOnLongClickListener(v -> { recentMedia(); return true; });
        AdapterView.OnItemClickListener click = (parent,view,position,id) -> {
            if (position >= 0 && position < rows.size()) activateRow(rows.get(position));
        };
        list.setOnItemClickListener(click); grid.setOnItemClickListener(click);
        AdapterView.OnItemLongClickListener longClick = (parent,view,position,id) ->
            position >= 0 && position < rows.size() && longClickRow(rows.get(position));
        list.setOnItemLongClickListener(longClick); grid.setOnItemLongClickListener(longClick);
        installRefreshGesture(list); installRefreshGesture(grid);
    }
    private void installRefreshGesture(AbsListView view) {
        final float[] start = new float[2]; final boolean[] atTop = {false};
        view.setOnTouchListener((target,event) -> {
            if (event.getActionMasked()==MotionEvent.ACTION_DOWN) {
                start[0]=event.getX(); start[1]=event.getY(); atTop[0]=view.getFirstVisiblePosition()==0 && (view.getChildCount()==0 || view.getChildAt(0).getTop()>=0);
            } else if(event.getActionMasked()==MotionEvent.ACTION_UP && atTop[0] && !selectionMode
                    && preferences.getBoolean("library_swipe_refresh", true)
                    && event.getY()-start[1]>Ui.dp(this,100) && Math.abs(event.getX()-start[0])<Ui.dp(this,60)) manualRefresh();
            return false;
        });
    }
    private void icon(String name, View.OnClickListener action) {
        IconView icon = new IconView(this,name,Ui.iconColor(this)); toolbar.addView(icon,new LinearLayout.LayoutParams(Ui.dp(this,48),Ui.dp(this,48))); icon.setOnClickListener(action);
    }
    private int focusedRowPosition(AbsListView active) {
        if (active == null) return AdapterView.INVALID_POSITION;
        View focused = getCurrentFocus();
        if (focused != null) {
            try {
                int pos = active.getPositionForView(focused);
                if (pos >= 0 && pos < rows.size()) return pos;
            } catch (Exception ignored) { }
        }
        return active.getSelectedItemPosition();
    }
    private static String rowKey(Row row) {
        return row.item != null ? "m:" + row.item.uri : "f:" + row.folder;
    }
    @Override public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (menuOpen) {
            if (keyCode == android.view.KeyEvent.KEYCODE_MENU || keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) {
                if (event.getRepeatCount() == 0) dismissMenu(false);
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP
                    || keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                    || keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                    || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) {
                View cur = getCurrentFocus();
                if ((cur == null || cur.getParent() != menuList) && menuFirstFocusable != null
                        && menuFirstFocusable.requestFocus()) {
                    return true;
                }
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_SEARCH
                    || keyCode == android.view.KeyEvent.KEYCODE_INFO
                    || keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY
                    || keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }
        if (keyCode == android.view.KeyEvent.KEYCODE_SEARCH) { openSearch(); return true; }
        if (keyCode == android.view.KeyEvent.KEYCODE_MENU || keyCode == android.view.KeyEvent.KEYCODE_INFO) {
            if (event.getRepeatCount() != 0) return true;
            AbsListView active = states.grid() ? grid : list;
            // Menu mirrors toolbar More. Only Info targets the focused row.
            if (keyCode == android.view.KeyEvent.KEYCODE_INFO && active.hasFocus()) {
                int pos = focusedRowPosition(active);
                if (pos >= 0 && pos < rows.size()) {
                    rowMenu(rows.get(pos));
                    return true;
                }
            }
            menu(searchExpanded ? searchBar : toolbar);
            return true;
        }
        if (keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            AbsListView active = states != null && states.grid() ? grid : list;
            int pos = focusedRowPosition(active);
            if (pos >= 0 && pos < rows.size() && rows.get(pos).item != null) open(rows.get(pos).item, "Auto", false);
            else playLast();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
    private void requestAccess() {
        requestAccess(false);
    }
    private void requestAccess(boolean explicit) {
        if (Build.VERSION.SDK_INT<23) return;
        ArrayList<String> needed = new ArrayList<>();
        String read = Build.VERSION.SDK_INT>=33 ? Manifest.permission.READ_MEDIA_VIDEO : Manifest.permission.READ_EXTERNAL_STORAGE;
        boolean selectedAccess=Build.VERSION.SDK_INT>=34 && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)==PackageManager.PERMISSION_GRANTED;
        if(explicit || checkSelfPermission(read)!=PackageManager.PERMISSION_GRANTED && !selectedAccess) {
            needed.add(read);
            if(Build.VERSION.SDK_INT>=34)needed.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        }
        if(Build.VERSION.SDK_INT<=28 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)!=PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED
            && (explicit || !preferences.getBoolean("asked_notifications", false))) {
            preferences.edit().putBoolean("asked_notifications", true).apply();
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if(!needed.isEmpty())requestPermissions(needed.toArray(new String[0]),ACCESS_REQUEST);
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants) { super.onRequestPermissionsResult(request,permissions,grants); refresh(); }
    @Override public void onResume() { super.onResume(); if (Ui.isDarkTheme(this) != appliedDarkTheme || Ui.isTelevision(this) != appliedTvMode) { recreate(); return; } activityStopped=false; if (thumbnailsDetached) { thumbnailsDetached = false; adapter.notifyDataSetChanged(); } if(repository!=null&&!directoryBusy){if(!directoryReady||recoveryNeeded())recoverDirectory(false);else{syncNavigation();refresh();}} }
    private boolean recoveryNeeded(){return FolderTransfer.recoveryPending(this)||folderRecovery!=null&&folderRecovery.needsAttention()||new DirectoryMutationGuard(this).pending()||preferences.contains("directory-completion-v1")||preferences.contains("folder-delete-completion-v1");}
    @Override public void onStop() {
        cancelProperties();
        if (sortMetadata != null) sortMetadata.cancel();
        for(Cancellation token:thumbnailRequests)token.cancel();thumbnailRequests.clear();
        activityStopped=true;
        folderDeleteGeneration++;if(folderDeletion!=null)folderDeletion.cancel();
        if(folderDeleteDialog!=null&&!directoryBusy)folderDeleteDialog.dismiss();
        dismissMenu(false);
        // Discovery belongs to the visible library. onResume starts a fresh scan.
        if(scan!=null)scan.cancel();
        if(scanTask!=null)scanTask.cancel(true);
        if(!isChangingConfigurations())clearSelection();
        super.onStop();
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW && activityStopped) {
            rowMarkers.clear();
            if (states != null) states.clearCache();
            detachThumbnails(list);
            detachThumbnails(grid);
            thumbnailsDetached = true;
        }
    }
    private static void detachThumbnails(AbsListView view) {
        if (view == null) return;
        for (int i = 0; i < view.getChildCount(); i++) {
            View child = view.getChildAt(i);
            Object tag = child == null ? null : child.getTag();
            if (tag instanceof Holder) ((Holder) tag).image.setImageDrawable(null);
        }
    }
    private void manualRefresh() {
        if(!destroyed&&!directoryBusy&&!directoryReady){recoverDirectory(false);return;}
        refresh();
    }
    private void refresh() {
        if(destroyed||!directoryReady||directoryBusy)return;
        sortMetadata.reset();
        if(scan!=null)scan.cancel(); if(scanTask!=null)scanTask.cancel(true); workers.purge();
        DirectoryMutationGuard directoryGuard=new DirectoryMutationGuard(this);
        if(recoveryNeeded()){loading=false;if(libraryWarning.isEmpty())libraryWarning="Finish folder recovery before refreshing videos";render();return;}
        final long directoryGeneration=directoryGuard.publicationGeneration();
        final Cancellation token = scan = new Cancellation(); loading=true; notice.setText("Loading videos…"); notice.setVisibility(View.VISIBLE);
        MediaRepository.Config config = new MediaRepository.Config(); config.includeHidden=preferences.getBoolean("show_hidden",false); config.respectNomedia=preferences.getBoolean("skip_nomedia_folders",true);
        final boolean limitedScan=Build.VERSION.SDK_INT>=30 && !Environment.isExternalStorageManager();
        final int videoAccessNotice=limitedScan && Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)!=PackageManager.PERMISSION_GRANTED
            ? Build.VERSION.SDK_INT>=34 && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)==PackageManager.PERMISSION_GRANTED
                ? R.string.library_selected_videos : R.string.library_video_access_off : 0;
        if(!limitedScan)config.fileRoots.add(Environment.getExternalStorageDirectory());
        for(String value:preferences.getStringSet("document_trees",Collections.<String>emptySet()))config.documentTrees.add(Uri.parse(value));
        config.excludedPaths.addAll(preferences.getStringSet("excluded_paths",Collections.<String>emptySet()));
        try { scanTask=workers.submit(() -> {
            try {
                MediaRepository.Result result=repository.discover(config,token);
                runOnUiThread(() -> { if(destroyed || token!=scan || token.isCancelled())return;
                    if(directoryGuard.pending()||directoryGuard.publicationGeneration()!=directoryGeneration){loading=false;libraryWarning="Folder operation changed; refresh after recovery";render();return;}
                    loading=false; media.clear(); media.addAll(result.items);documentFolders=result.documentFolders;
                    Set<Uri> existing=new HashSet<>(); for(MediaItem item:media)existing.add(item.uri); selected.retainAll(existing);
                    libraryWarning=TextUtils.join("\n",result.warnings);
                    if(limitedScan)libraryWarning=getString(R.string.library_limited_scan)+(libraryWarning.isEmpty()?"":"\n"+libraryWarning);
                    if(videoAccessNotice!=0)libraryWarning=getString(videoAccessNotice)+"\n"+libraryWarning;
                    render();if(searchExpanded){search.setAdapter(new SearchSuggestions());showSearchSuggestions();} });
            } catch(Exception error) { runOnUiThread(() -> { if(!destroyed && token==scan && !token.isCancelled()) { loading=false; libraryWarning=message(error); render(); } }); }
        }); } catch(java.util.concurrent.RejectedExecutionException busy) {
            token.cancel();if(scan==token){scan=null;scanTask=null;}
            loading=false;libraryWarning="Library refresh was not started because other file operations are still running. Wait, then retry Refresh manually.";render();
        }
    }
    private PlaybackStateStore.MarkerState markerState(Uri uri) {
        PlaybackStateStore.MarkerState value = rowMarkers.get(uri);
        return value == null ? PlaybackStateStore.MarkerState.EMPTY : value;
    }
    private String focusedRowKey() {
        // Preferences may already point at the other view. The visible adapter
        // still represents the old ordering until notifyDataSetChanged().
        if (grid == null || list == null || rows.isEmpty()) return lastFocusedRowKey;
        AbsListView active = grid.getVisibility() == View.VISIBLE ? grid : list;
        int pos = focusedRowPosition(active);
        View child = active.getChildAt(pos - active.getFirstVisiblePosition());
        if (child != null && child.getTag() instanceof Holder)
            return ((Holder) child.getTag()).key;
        return pos >= 0 && pos < rows.size() ? rowKey(rows.get(pos)) : lastFocusedRowKey;
    }
    private void render() {
        render(focusedRowKey());
    }
    private void render(String focusKey) {
        if(destroyed)return;
        lastFocusedRowKey = focusKey;
        focusGeneration++;
        sortMetadata.cancel();
        rows.clear(); rowMarkers.clear();
        renderGrid = states.grid();
        renderTextPrimary = Ui.textPrimary(this);
        renderTextSecondary = Ui.textSecondary(this);
        // A recreated Activity can render while another worker owns the writer gate.
        // Its busy screen publishes no media and must not read/migrate gated settings.
        if(directoryBusy){
            navigateUp.setVisibility(View.GONE);navigateUp.setContentDescription("Navigate up");
            title.setText(getString(R.string.app_name));
            notice.setText(libraryWarning.isEmpty()?"Checking folder operation…":libraryWarning);notice.setVisibility(View.VISIBLE);
            list.setVisibility(renderGrid?View.GONE:View.VISIBLE);grid.setVisibility(renderGrid?View.VISIBLE:View.GONE);
            adapter.notifyDataSetChanged();return;
        }
        if(selectedCount()>0)selectionMode=true;
        int viewMode = states.libraryView();
        MediaRepository.Sort sort = sorting.selected();
        boolean sortAsc = sorting.ascending(sort);
        boolean cmpAsc = sorting.comparisonAscending(sort);
        renderFields = libraryFields();
        renderNewBadgeDays = states.integerPreference("new_badge_days", 7);
        renderNowMs = System.currentTimeMillis();
        DateFormat dateFormat = renderFields.contains("date") ? DateFormat.getDateInstance() : null;
        List<MediaItem> scope = LibraryPlanner.visibleScope(media, documentFolders, viewMode, folder, query);
        rowMarkers.putAll(states.readMarkerStates(scope));
        boolean globalOverride = !preferences.getBoolean("play_last_in_folder", true)
            && (!query.isEmpty() || viewMode == 1 || folder != null);
        Uri globalUri = globalOverride ? states.lastPlayedUri() : null;
        if (globalUri != null && !rowMarkers.containsKey(globalUri)) {
            PlaybackStateStore.MarkerState gm = states.readMarkerState(globalUri);
            if (gm != PlaybackStateStore.MarkerState.EMPTY) rowMarkers.put(globalUri, gm);
        }
        LibraryPlanner.Plan plan = LibraryPlanner.planFromScope(
            scope, documentFolders, viewMode, folder, query,
            sort, sortAsc, cmpAsc, this::markerState,
            globalOverride, globalUri, renderNewBadgeDays, renderNowMs,
            this::folderLabel, this::treeRoot);
        lastPlayedItem = plan.lastPlayed.scopedItem;
        lastPlayedUri = plan.lastPlayed.candidateUri;
        lastPlayedThreshold = plan.lastPlayed.badgeThreshold;
        for (LibraryPlanner.FolderEntry entry : plan.folders) {
            rows.add(new Row(entry.label, entry.description, entry.path, null));
        }
        boolean showWatchedField = renderFields.contains("state");
        for (MediaItem item : plan.items) {
            rows.add(new Row(item.name, mediaInfo(item, renderFields, showWatchedField && markerState(item.uri).watched, dateFormat), null, item));
        }
        Set<Uri> visibleMedia=new HashSet<>();Set<String> visibleFolders=new HashSet<>();
        for(Row row:rows)if(row.item!=null)visibleMedia.add(row.item.uri);else visibleFolders.add(row.folder);
        int previousCount=selectedCount();selected.retainAll(visibleMedia);selectedFolders.retainAll(visibleFolders);
        if(previousCount>0&&selectedCount()==0)selectionMode=false;
        navigateUp.setVisibility(selectionMode || folder!=null || !query.isEmpty()?View.VISIBLE:View.GONE);
        navigateUp.setContentDescription(selectionMode?"Done":"Navigate up");
        title.setText(!selectionMode ? !query.isEmpty()?"Search for '"+query+"'":folder==null ? getString(R.string.app_name) : folderLabel(folder) : selectedCount()+" / "+rows.size()+" selected");
        if(!libraryWarning.isEmpty()) { notice.setText(libraryWarning); notice.setVisibility(View.VISIBLE); }
        else if(rows.isEmpty()) { notice.setText(loading?"Loading videos…":query.isEmpty()?"No videos found. Choose a folder or open a video.":"No matching videos"); notice.setVisibility(View.VISIBLE); }
        else notice.setVisibility(View.GONE);
        if (lastButton != null)
            lastButton.setVisibility(preferences.getBoolean("library_show_fab", true) ? View.VISIBLE : View.GONE);
        list.setVisibility(renderGrid?View.GONE:View.VISIBLE); grid.setVisibility(renderGrid?View.VISIBLE:View.GONE); adapter.notifyDataSetChanged();
        restoreFocus();
        if(!loading&&!activityStopped)enrichSortRows(sort,sortAsc);
    }
    private void restoreFocus() {
        final int generation = ++focusGeneration;
        AbsListView active = states.grid() ? grid : list;
        int restorePos = -1;
        if (lastFocusedRowKey != null) {
            for (int i = 0; i < rows.size(); i++) {
                if (lastFocusedRowKey.equals(rowKey(rows.get(i)))) { restorePos = i; break; }
            }
        }
        if (restorePos < 0 && preferences.getBoolean("scroll_to_last_media", false) && lastPlayedItem != null) {
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i).item != null && rows.get(i).item.uri.equals(lastPlayedItem.uri)) { restorePos = i; break; }
            }
        }
        if (!rows.isEmpty() && !searchExpanded && Ui.isTelevision(this)) {
            final int targetPos = restorePos >= 0 ? restorePos : 0;
            active.post(() -> {
                if (destroyed || generation != focusGeneration || searchExpanded || rows.isEmpty() || menuOpen) return;
                int clamped = Math.min(targetPos, rows.size() - 1);
                active.setSelection(clamped);
                if (getCurrentFocus() == null || getCurrentFocus().getParent() == toolbar) {
                    active.requestFocus();
                }
            });
        } else if (restorePos >= 0) {
            final int pos = restorePos;
            active.post(() -> {
                if (!destroyed && generation == focusGeneration) active.setSelection(pos);
            });
        }
    }
    private void enrichSortRows(MediaRepository.Sort sort,boolean ascending){
        if(sort!=MediaRepository.Sort.DURATION&&sort!=MediaRepository.Sort.RESOLUTION&&sort!=MediaRepository.Sort.FRAME_RATE)return;
        final ArrayList<MediaItem> inputs=new ArrayList<>();
        final ArrayList<Row> folders=new ArrayList<>();
        final Set<String> fields=renderFields;final Set<Uri> watched=new HashSet<>();
        for(Row row:rows)if(row.item==null)folders.add(row);else{
            inputs.add(row.item);PlaybackStateStore.MarkerState value=rowMarkers.get(row.item.uri);
            if(value!=null&&value.watched)watched.add(row.item.uri);
        }
        final Map<Uri,PlaybackStateStore.MarkerState> capturedMarkers=new HashMap<>(rowMarkers);
        final int newDays=renderNewBadgeDays;final long now=renderNowMs,threshold=lastPlayedThreshold;
        sortNeedsFrameRate=sort==MediaRepository.Sort.RESOLUTION||sort==MediaRepository.Sort.FRAME_RATE;
        final boolean rateRequired=sortNeedsFrameRate;
        sortMetadata.start(inputs,sort==MediaRepository.Sort.DURATION?1:sort==MediaRepository.Sort.RESOLUTION?2:4,
            item->rateRequired||item.durationMs==0,
            values->{
                // All state used below was captured by render; no gated settings/history reads.
                if(destroyed||directoryBusy||loading||activityStopped)return;
                IdentityHashMap<MediaItem,MediaItem> replacements=new IdentityHashMap<>();
                for(int i=0;i<inputs.size();i++)replacements.put(inputs.get(i),values.get(i));
                for(int i=0;i<media.size();i++){
                    MediaItem value=replacements.get(media.get(i));if(value!=null)media.set(i,value);
                }
                ArrayList<MediaItem> ordered=new ArrayList<>(values);
                MediaRepository.sortByMarkers(ordered,sort,ascending,
                    uri->{PlaybackStateStore.MarkerState value=capturedMarkers.get(uri);return value==null?PlaybackStateStore.MarkerState.EMPTY:value;},
                    newDays,now,threshold);
                lastFocusedRowKey = focusedRowKey();
                DateFormat dateFormat = fields.contains("date") ? DateFormat.getDateInstance() : null;
                rows.clear();rows.addAll(folders);
                for(MediaItem item:ordered)rows.add(new Row(item.name,mediaInfo(item,fields,watched.contains(item.uri),dateFormat),null,item));
                adapter.notifyDataSetChanged();
                restoreFocus();
            });
    }
    private Set<String> libraryFields(){return new HashSet<>(preferences.getStringSet("library_fields",new HashSet<>(Arrays.asList("duration","size"))));}
    private static String mediaInfo(MediaItem item,Set<String> fields,boolean watched,DateFormat dateFormat) {
        List<String> info=new ArrayList<>(4);
        if(fields.contains("size"))info.add(Ui.size(item.size));
        if(fields.contains("duration") && item.durationMs>0)info.add(Ui.time(item.durationMs));
        if(fields.contains("resolution") && item.width>0 && item.height>0)info.add(item.width+" × "+item.height);
        if(fields.contains("date") && item.modifiedMs>0)info.add((dateFormat!=null?dateFormat:DateFormat.getDateInstance()).format(new Date(item.modifiedMs)));
        if(fields.contains("type"))info.add(item.mimeType);
        if(fields.contains("state"))info.add(watched?"Watched":"Unwatched");
        return TextUtils.join(" · ",info);
    }
    private void invalidateMedia(Uri uri){thumbnails.invalidate(uri);metadata.invalidate(uri);}
    private String treeRoot(String parent) {
        if(parent.startsWith("content:"))try { Uri uri=Uri.parse(parent); return DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri)).toString(); }catch(IllegalArgumentException ignored) { return parent; }
        String external=Environment.getExternalStorageDirectory().getPath(); return parent.equals(external)||parent.startsWith(external+"/")?external:parent;
    }
    private String treeChild(String current,String parent) {
        return LibraryPlanner.treeChild(current, parent, documentFolders);
    }
    private String folderLabel(String path) {
        if(path==null)return getString(R.string.app_name);
        if(path.startsWith("content:"))return documentFolders.label(path);
        if(path.equals(Environment.getExternalStorageDirectory().getPath()))return "Internal storage"; String label=new File(path).getName(); return label.isEmpty()?path:label;
    }
    private int selectedCount(){return selected.size()+selectedFolders.size();}
    private boolean isSelected(Row row){return row.item==null?selectedFolders.contains(row.folder):selected.contains(row.item.uri);}
    private void clearSelection(){cancelProperties();selected.clear();selectedFolders.clear();selectionMode=false;}
    private void selectRow(Row row){cancelProperties();selectionMode=true;if(row.item==null)selectedFolders.add(row.folder);else selected.add(row.item.uri);}
    private void toggleRow(Row row){
        cancelProperties();
        if(isSelected(row)){if(row.item==null)selectedFolders.remove(row.folder);else selected.remove(row.item.uri);}
        else selectRow(row);
        selectionMode=selectedCount()>0;render();
    }
    private void selectAllRows(){
        cancelProperties();
        boolean all=true;for(Row row:rows)if(!isSelected(row)){all=false;break;}
        selected.clear();selectedFolders.clear();selectionMode=!rows.isEmpty();
        if(!all)for(Row row:rows)selectRow(row);
        render();
    }
    private void activateRow(Row row) {
        if(selectionMode){toggleRow(row);return;}
        if(row.item==null){folderTrail.add(folder);folder=row.folder;clearSelection();render(null);}
        else open(row.item,"Auto",false);
    }
    private boolean longClickRow(Row row) {
        toggleRow(row);
        return true;
    }
    private void open(MediaItem item,String decoder,boolean onlySelection) {
        ArrayList<String> queue=new ArrayList<>();
        if(onlySelection) {
            List<MediaItem> playback=expandedSelection();if(playback.isEmpty())return;
            item=playback.get(0);for(MediaItem entry:playback)queue.add(entry.uri.toString());
        } else for(Row row:rows)if(row.item!=null)queue.add(row.item.uri.toString());
        launch(item.uri,item.name,decoder,queue);
    }
    private boolean canPlaySelection() {
        if(selectedCount()==0)return false;
        // Document folder expansion needs its own provider/ordering qualification.
        for(String path:selectedFolders)if(!path.startsWith(File.separator))return false;
        return true;
    }
    private List<MediaItem> expandedSelection() {
        LinkedHashMap<Uri,MediaItem> queue=new LinkedHashMap<>();
        if(!canPlaySelection())return new ArrayList<>();
        for(Row row:rows) {
            if(!isSelected(row))continue;
            if(row.item!=null){if(!queue.containsKey(row.item.uri))queue.put(row.item.uri,row.item);}
            else {
                List<MediaItem> expansion=new ArrayList<>();
                for(MediaItem entry:media)if(row.folder.equals(entry.parent)
                    || states.libraryView()==1 && treeChild(row.folder,entry.parent)!=null)expansion.add(entry);
                Collections.sort(expansion,(left,right)->MediaRepository.naturalCompare(
                    left.file!=null?left.file.getPath():new File(left.parent,left.name).getPath(),
                    right.file!=null?right.file.getPath():new File(right.parent,right.name).getPath()));
                for(MediaItem entry:expansion)if(!queue.containsKey(entry.uri))queue.put(entry.uri,entry);
            }
        }
        return new ArrayList<>(queue.values());
    }
    private void launch(Uri uri,String name,String decoder,ArrayList<String> queue) {
        if(directoryBusy||recoveryNeeded()){Ui.message(this,"Finish folder recovery before starting playback");return;}
        // Stop library background probes/thumbnails/scans immediately so playback starts uncontended.
        cancelProperties();
        if(sortMetadata!=null)sortMetadata.cancel();
        for(Cancellation token:thumbnailRequests)token.cancel();
        thumbnailRequests.clear();
        if(scan!=null)scan.cancel();
        if(scanTask!=null)scanTask.cancel(true);
        states.rememberMedia(uri,states.read(uri),name,false);
        Intent intent=new Intent(this,PlayerActivity.class).setData(uri).putExtra("title",name).putExtra("decoder",decoder).putStringArrayListExtra("queue",queue).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        PlaybackContext.fromMedia(media,queue,uri).apply(intent,uri);
        intent.setClipData(ClipData.newRawUri(name,uri)); startActivity(intent);
    }
    private void rowMenu(Row row) {
        menu(searchExpanded ? searchBar : toolbar, selectionMode ? null : row);
    }
    private void menu(View anchor) {
        menu(anchor, null);
    }
    private void ensureMenuOverlay() {
        if (menuOverlay != null || rootContainer == null) return;
        FrameLayout scrim = new FrameLayout(this);
        scrim.setVisibility(View.GONE);
        scrim.setClickable(true);
        scrim.setFocusable(false);
        scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        scrim.setOnClickListener(v -> dismissMenu(false));
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setSmoothScrollingEnabled(false);
        scroll.setClickable(true);
        scroll.setFocusable(false);
        android.graphics.drawable.GradientDrawable card = new android.graphics.drawable.GradientDrawable();
        card.setCornerRadius(Ui.dp(this, 6));
        card.setColor(appliedDarkTheme ? 0xff1e1a2e : 0xffffffff);
        card.setStroke(Math.max(1, Ui.dp(this, 1)), appliedDarkTheme ? 0x66a78bfa : 0x331c1926);
        scroll.setBackground(card);
        scroll.setElevation(Ui.dp(this, 6));
        scroll.setClipToOutline(true);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setMinimumWidth(Ui.dp(this, 204));
        int vPad = Ui.dp(this, 6);
        panel.setPadding(0, vPad, 0, vPad);
        scroll.addView(panel, new FrameLayout.LayoutParams(-2, -2));
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        cardParams.topMargin = Ui.dp(this, 4);
        cardParams.bottomMargin = Ui.dp(this, 8);
        cardParams.setMarginEnd(Ui.dp(this, 8));
        cardParams.setMarginStart(Ui.dp(this, 8));
        scrim.addView(scroll, cardParams);
        rootContainer.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        menuOverlay = scrim;
        menuScroll = scroll;
        menuList = panel;
    }
    private boolean dismissMenu(boolean accepted) {
        if (!menuOpen) return false;
        menuOpen = false;
        Row temp = menuTemporaryRow;
        View previousFocus = menuPreviousFocus;
        menuTemporaryRow = null;
        menuPreviousFocus = null;
        menuFirstFocusable = null;
        if (menuOverlay != null) menuOverlay.setVisibility(View.GONE);
        if (mainContent != null) {
            mainContent.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
            mainContent.setImportantForAccessibility(mainContentImportantForAccessibility);
        }
        if (!accepted && temp != null && !destroyed && selectedCount() == 1 && isSelected(temp)) {
            clearSelection();
            render(rowKey(temp));
        } else if (!destroyed && previousFocus != null
                && previousFocus.isAttachedToWindow()
                && previousFocus.getVisibility() == View.VISIBLE
                && previousFocus.isFocusable()) {
            previousFocus.requestFocus();
        }
        return true;
    }
    private void menu(View anchor, Row temporaryRow) {
        if (menuOpen) { dismissMenu(false); return; }
        if(directoryBusy){Ui.message(this,"Finishing folder operation…");return;}
        if(folderDeletion!=null&&folderDeleteDialog==null){Ui.message(this,"Checking selected folder…");return;}
        if (rootContainer == null) return;
        menuPreviousFocus = getCurrentFocus();
        menuTemporaryRow = temporaryRow;
        if (temporaryRow != null) selectRow(temporaryRow);
        List<LibraryMenuEntries.Entry> entries = LibraryMenuEntries.build(
            selectionMode, !selectedFolders.isEmpty(), !selected.isEmpty(),
            canPlaySelection(), canRenameFolder(), canDeleteFolder(), canTransferFolder(),
            recoveryNeeded(), Build.VERSION.SDK_INT);
        ensureMenuOverlay();
        if (mainContent != null) {
            menuOverlay.setPadding(mainContent.getPaddingLeft(), mainContent.getPaddingTop(),
                mainContent.getPaddingRight(), mainContent.getPaddingBottom());
        }
        int enabledColor = appliedDarkTheme ? 0xfff5f3ff : 0xff1c1926;
        int disabledColor = appliedDarkTheme ? 0x66f5f3ff : 0x661c1926;
        int hPad = Ui.dp(this, 16);
        int vPad = Ui.dp(this, 10);
        int minH = Ui.dp(this, 44);
        while (menuRowPool.size() < entries.size()) {
            TextView row = new TextView(this);
            row.setId(View.generateViewId());
            row.setTextSize(15);
            row.setSingleLine(true);
            row.setEllipsize(TextUtils.TruncateAt.END);
            row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            row.setMinHeight(minH);
            row.setPadding(hPad, vPad, hPad, vPad);
            row.setBackground(Ui.focusDrawable(this, 4, 0x00000000));
            menuList.addView(row, new LinearLayout.LayoutParams(-1, -2));
            menuRowPool.add(row);
        }
        ArrayList<TextView> focusableRows = new ArrayList<>(entries.size());
        for (int i = 0; i < menuRowPool.size(); i++) {
            TextView row = menuRowPool.get(i);
            if (i >= entries.size()) {
                row.setVisibility(View.GONE);
                row.setOnClickListener(null);
                row.setOnKeyListener(null);
                continue;
            }
            final LibraryMenuEntries.Entry entry = entries.get(i);
            row.setVisibility(View.VISIBLE);
            row.setText(entry.title);
            row.setEnabled(entry.enabled);
            row.setFocusable(entry.enabled);
            row.setClickable(entry.enabled);
            row.setTextColor(entry.enabled ? enabledColor : disabledColor);
            if (entry.enabled) {
                focusableRows.add(row);
                row.setOnClickListener(v -> {
                    Row temp = menuTemporaryRow;
                    dismissMenu(true);
                    if (temp != null) render(rowKey(temp));
                    action(entry.title);
                });
            } else {
                row.setOnClickListener(null);
                row.setOnKeyListener(null);
            }
        }
        for (int i = 0; i < focusableRows.size(); i++) {
            final int index = i;
            TextView row = focusableRows.get(i);
            int selfId = row.getId();
            row.setNextFocusLeftId(selfId);
            row.setNextFocusRightId(selfId);
            row.setNextFocusUpId(i == 0 ? selfId : focusableRows.get(i - 1).getId());
            row.setNextFocusDownId(i == focusableRows.size() - 1 ? selfId : focusableRows.get(i + 1).getId());
            row.setOnKeyListener((v, keyCode, event) -> {
                if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                        || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) {
                    return true;
                }
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) {
                    if (index > 0) focusableRows.get(index - 1).requestFocus();
                    return true;
                }
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (index + 1 < focusableRows.size()) focusableRows.get(index + 1).requestFocus();
                    return true;
                }
                return false;
            });
        }
        menuScroll.scrollTo(0, 0);
        if (mainContent != null) {
            mainContent.clearFocus();
            mainContent.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            mainContentImportantForAccessibility = mainContent.getImportantForAccessibility();
            mainContent.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        menuOverlay.setVisibility(View.VISIBLE);
        menuOpen = true;
        menuFirstFocusable = focusableRows.isEmpty() ? null : focusableRows.get(0);
        if (menuFirstFocusable != null) {
            menuFirstFocusable.requestFocus();
            menuFirstFocusable.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED);
        }
    }
    private List<MediaItem> selection() { List<MediaItem> output=new ArrayList<>(); for(MediaItem item:media)if(selected.contains(item.uri))output.add(item); return output; }
    private void action(String choice) {
        cancelProperties();
        if(choice.equals("Retry folder recovery")){recoverDirectory(true);return;}
        if(choice.equals("Folder recovery details")){if(folderRecovery!=null)showFolderRecovery(folderRecovery,null);return;}
        if(directoryBusy){Ui.message(this,"Finishing folder operation…");return;}
        // Folder rows are distinct selections, never implicit media-file mutations.
        // Playback/sharing/Properties expansion is read-only; Hide changes scan exclusions.
        if(!selectedFolders.isEmpty() && !choice.equals("Select all") && !choice.equals("Clear selection")
            && !choice.equals("Rename folder") && !choice.equals("Delete folder") && !choice.equals("Copy folder") && !choice.equals("Move folder") && !(canPlaySelection() && (choice.equals("Play") || choice.equals("Play with decoder")
                || choice.equals("Share") || choice.equals("Hide folder") || choice.equals("Properties"))))return;
        List<MediaItem> items=selection();
        switch(choice) {
            case "Refresh": manualRefresh(); break;
            case "View": new AlertDialog.Builder(this).setTitle("View").setItems(new String[]{"All folders","Folders","Files"},(d,index) -> { preferences.edit().putInt("library_view_mode",index).apply(); folder=null; folderTrail.clear(); clearSelection(); render(); }).show(); break;
            case "Sort": sortDialog(); break;
            case "Fields": fieldsDialog(); break;
            case "Search history": historyDialog("search_history","Recent searches",this::submitSearch); break;
            case "Network shares": NetworkSharesUi.show(this,preferences); break;
            case "Open URL": urlDialog(); break;
            case "Open video": picker(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true),PICK_MEDIA); break;
            case "Choose folder": picker(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),PICK_ROOT); break;
            case "Video access": requestAccess(true); break;
            case "All file access": allFileAccess(); break;
            case "Settings": startActivity(new Intent(this,SettingsActivity.class)); break;
            case "Play last": playLast(); break;
            case "Playback history": recentMedia(); break;
            case "Select all": selectAllRows();break;
            case "Clear selection": clearSelection(); render(); break;
            case "Play": if(canPlaySelection())open(null,"Auto",true); break;
            case "Play with decoder": if(canPlaySelection())new AlertDialog.Builder(this).setTitle("Decoder").setItems(new String[]{"Auto","HW","HW (GPU)","SW"},(d,index) -> open(null,new String[]{"Auto","HW","HW (GPU)","SW"}[index],true)).show(); break;
            case "Mark as…": new AlertDialog.Builder(this).setTitle("Mark as")
                .setItems(new String[]{"Last played","New","Finished","None"},(d,index) ->
                    fileBatch(items,"Update library marker",item -> {
                        if(!states.markAs(item.uri,LibraryMarkers.Marker.values()[index]))
                            throw new java.io.IOException("State could not be saved");
                    })).show(); break;
            case "Rename folder": prepareFolderRename(); break;
            case "Delete folder": prepareFolderDelete(); break;
            case "Copy folder": chooseFolderTransfer(false); break;
            case "Move folder": chooseFolderTransfer(true); break;
            case "Rename": if(items.size()==1) { final MediaItem renameTarget = items.get(0); Ui.input(this,"Rename",LocalSubtitleRename.editableStem(renameTarget.name),android.text.InputType.TYPE_CLASS_TEXT,value -> prepareRename(renameTarget,LocalSubtitleRename.preserveExtension(renameTarget.name,value.trim()))); } else Ui.message(this,"Select one video to rename"); break;
            case "Delete": if(!items.isEmpty())prepareDelete(items); break;
            case "Move": case "Copy": pendingSources.clear(); pendingSources.addAll(items); picker(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),"Move".equals(choice)?PICK_MOVE:PICK_COPY); break;
            case "Share": List<MediaItem> streams=expandedSelection();if(!streams.isEmpty())submit(() -> {
                try { Intent share=repository.shareIntent(streams); runOnUiThread(() -> {
                    if(!destroyed)startActivity(Intent.createChooser(share,streams.size()==1?"Share video":"Share videos"));
                }); }catch(Exception error) { runOnUiThread(() -> { if(!destroyed)Ui.message(this,message(error)); }); }
            }); break;
            case "Hide folder": hideFolders(); break;
            case "Rebuild thumbnail": for(MediaItem item:items)invalidateMedia(item.uri); render(); break;
            case "Properties": selectionProperties(); break;
        }
    }
    private void hideFolders() {
        if(selectedFolders.isEmpty() || !canPlaySelection())return;
        ArrayList<String> paths=new ArrayList<>();
        for(Row row:rows)if(row.item==null && selectedFolders.contains(row.folder))paths.add(row.folder);
        if(paths.isEmpty())return;
        new AlertDialog.Builder(this).setTitle("Hide folders?")
            .setMessage("Hide these folders and their videos only in mpvTV? Files stay on your device and remain available to other apps. Restore them in Settings → Library → Hidden and excluded folders.\n\n"+android.text.TextUtils.join("\n",paths))
            .setNegativeButton("Cancel",null).setPositiveButton("Hide",(dialog,which) -> {
                synchronized(DirectoryRenameJournal.LOCK) {
                if(new DirectoryMutationGuard(this).blocksPathPreference("excluded_paths")){Ui.message(this,"Finish folder recovery before changing folders");return;}
                Set<String> excluded=new HashSet<>(preferences.getStringSet("excluded_paths",Collections.<String>emptySet()));
                excluded.addAll(paths);
                if(!preferences.edit().putStringSet("excluded_paths",excluded).commit()) { Ui.message(this,"Unable to save hidden folders"); return; }
                }
                clearSelection();refresh();
            }).show();
    }
    private void fieldsDialog() {
        String[] keys={"duration","size","resolution","date","type","state"}, labels={"Duration","Size","Resolution","Date","Type","Watched state"};
        Set<String> fields=new HashSet<>(preferences.getStringSet("library_fields",new HashSet<>(Arrays.asList("duration","size")))); boolean[] checked=new boolean[keys.length];
        for(int i=0;i<keys.length;i++)checked[i]=fields.contains(keys[i]);
        new AlertDialog.Builder(this).setTitle("Visible fields").setMultiChoiceItems(labels,checked,(d,index,on) -> { if(on)fields.add(keys[index]); else fields.remove(keys[index]); }).setPositiveButton("OK",(d,w) -> { preferences.edit().putStringSet("library_fields",fields).apply(); render(); }).setNegativeButton("Cancel",null).show();
    }
    private void sortDialog() {
        String[] labels={"Name","Date","Size","Duration","Resolution","Type","Folder","Watched state","Watch time","Frame rate","Reverse order"};
        new AlertDialog.Builder(this).setTitle("Sort").setItems(labels,(d,index) -> { if(index==10)sorting.reverse(); else sorting.select(MediaRepository.Sort.values()[index]); render(); }).show();
    }
    private void urlDialog() {
        LinearLayout container=new LinearLayout(this); container.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 20); container.setPadding(pad, Ui.dp(this, 12), pad, Ui.dp(this, 4));
        AutoCompleteTextView input=new AutoCompleteTextView(this); input.setSingleLine(true); input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_URI);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        input.setHint("https://…");
        input.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_dropdown_item_1line,states.history("url_history"))); input.setThreshold(1);
        input.setText(preferences.getString("last_url",""));
        ClipboardManager clipboard=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
        if(clipboard!=null && clipboard.hasPrimaryClip()) { ClipData clip=clipboard.getPrimaryClip(); if(clip!=null && clip.getItemCount()>0) { CharSequence raw=clip.getItemAt(0).coerceToText(this); String trimmed=raw==null?"":raw.toString().trim(); if(trimmed.matches("^(https?|rtsp|rtp|udp|ftp|file|content)://.*"))input.setText(trimmed); } }
        container.addView(input, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout actions=new LinearLayout(this); actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, Ui.dp(this, 8), 0, 0);
        Button pasteBtn=new Button(this); pasteBtn.setText("Paste");
        pasteBtn.setOnClickListener(v -> {
            ClipboardManager cm=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
            CharSequence raw=null;
            if(cm!=null && cm.hasPrimaryClip()) {
                ClipData clip=cm.getPrimaryClip();
                if(clip!=null && clip.getItemCount()>0) raw=clip.getItemAt(0).coerceToText(this);
            }
            String text=raw==null?"":raw.toString().trim();
            if(text.isEmpty()) { Ui.message(this, "Clipboard is empty"); return; }
            input.setError(null);
            input.setText(text);
            input.setSelection(text.length());
        });
        Button clearBtn=new Button(this); clearBtn.setText("Clear");
        clearBtn.setOnClickListener(v -> { input.setError(null); input.setText(""); input.requestFocus(); });
        LinearLayout.LayoutParams btnLp=new LinearLayout.LayoutParams(-2, -2);
        btnLp.setMargins(0, 0, Ui.dp(this, 8), 0);
        actions.addView(pasteBtn, btnLp);
        actions.addView(clearBtn, new LinearLayout.LayoutParams(-2, -2));
        container.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Open URL").setView(container)
            .setPositiveButton("Open",null)
            .setNeutralButton("Recent", (d, w) -> historyDialog("url_history", "Recent URLs", chosen -> {
                Uri uri = Uri.parse(chosen);
                if (NetworkRequest.isAllowedScheme(uri.getScheme()))
                    launch(uri, NetworkRequest.sanitizedTitle(chosen), "Auto", new ArrayList<>());
            }))
            .setNegativeButton("Cancel",null).create();
        Runnable submit = () -> {
            String value=input.getText().toString().trim(); if(value.isEmpty()){input.setError("Enter a URL");return;} if(!value.contains("://"))value="http://"+value;
            Uri uri=Uri.parse(value); if(uri.getScheme()==null || !NetworkRequest.isAllowedScheme(uri.getScheme())){input.setError("Unsupported or invalid URL scheme");return;}
            if(!states.rememberUrl(value)){input.setError("Unable to save this location; finish folder recovery if pending");return;}
            dialog.dismiss(); launch(uri,NetworkRequest.sanitizedTitle(value),"Auto",new ArrayList<>());
        };
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                || (event != null && event.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER && event.getAction() == android.view.KeyEvent.ACTION_DOWN)) {
                submit.run(); return true;
            }
            return false;
        });
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submit.run())); dialog.show();
    }
    private void allFileAccess() {
        if(Build.VERSION.SDK_INT>=30)try { startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,Uri.parse("package:"+getPackageName()))); }
        catch(android.content.ActivityNotFoundException missing) { try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }catch(Exception error) { Ui.message(this,"Choose a document folder to grant access"); } }
        else requestAccess();
    }
    private void picker(Intent intent,int request) { try { startActivityForResult(intent,request); }catch(android.content.ActivityNotFoundException error) { Ui.message(this,"No Android file picker is installed"); } }
    private void openSearch() {
        searchExpanded=true;toolbar.setVisibility(View.GONE);searchBar.setVisibility(View.VISIBLE);
        search.setAdapter(new SearchSuggestions());search.setText("",false);search.requestFocus();
        ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(search,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        search.post(this::showSearchSuggestions);
    }
    private void showSearchSuggestions() {
        if(!searchExpanded)return;
        SearchSuggestions adapter=(SearchSuggestions)search.getAdapter();
        if(adapter!=null)adapter.getFilter().filter(search.getText(),count->{if(searchExpanded && count>0)search.showDropDown();});
    }
    private void closeSearch() {
        searchExpanded=false;search.dismissDropDown();search.setText("",false);search.clearFocus();
        ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(search.getWindowToken(),0);
        searchBar.setVisibility(View.GONE);toolbar.setVisibility(View.VISIBLE);
        AbsListView active = states != null && states.grid() ? grid : list;
        if (active != null && !rows.isEmpty()) active.post(active::requestFocus);
    }
    private void submitSearch(String value) {
        if(!LibrarySearch.canSubmit(value))return;
        states.recordHistory("search_history",value);query=value;clearSelection();closeSearch();render();
    }
    private static final class SuggestionHolder {
        final LinearLayout row;
        final TextView text;
        final IconView refine;
        final boolean tv;
        SuggestionHolder(LinearLayout row, TextView text, IconView refine, boolean tv) {
            this.row = row; this.text = text; this.refine = refine; this.tv = tv;
        }
    }
    private final class SearchSuggestions extends BaseAdapter implements Filterable {
        private List<String> values=Collections.emptyList();private final List<String> names;
        SearchSuggestions(){TreeSet<String> unique=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);for(MediaItem item:media)unique.add(item.name);names=new ArrayList<>(unique);}
        public int getCount(){return values.size();}public String getItem(int at){return values.get(at);}public long getItemId(int at){return at;}
        public View getView(int at,View recycled,ViewGroup parent){
            final String suggestion=getItem(at);
            boolean tv = appliedTvMode;
            SuggestionHolder h = recycled != null && recycled.getTag() instanceof SuggestionHolder ? (SuggestionHolder) recycled.getTag() : null;
            if (h == null || h.tv != tv) {
                LinearLayout row=new LinearLayout(MainActivity.this);row.setOrientation(LinearLayout.HORIZONTAL);row.setGravity(Gravity.CENTER_VERTICAL);row.setMinimumHeight(Ui.dp(MainActivity.this,56));
                TextView text=Ui.text(MainActivity.this,"",18,Ui.textPrimary(MainActivity.this));text.setGravity(Gravity.CENTER_VERTICAL);text.setPadding(Ui.dp(MainActivity.this,24),0,Ui.dp(MainActivity.this,12),0);
                if (!tv) Ui.makeFocusable(text,6,0x00000000);
                row.addView(text,new LinearLayout.LayoutParams(0,-2,1));
                IconView refine = null;
                if (!tv) {
                    refine=new IconView(MainActivity.this,"Refine",Ui.rowIconColor(MainActivity.this));refine.setContentDescription("Refine query");
                    Ui.makeFocusable(refine,6,0x00000000);
                    row.addView(refine,new LinearLayout.LayoutParams(Ui.dp(MainActivity.this,48),Ui.dp(MainActivity.this,56)));
                }
                h = new SuggestionHolder(row, text, refine, tv);
                row.setTag(h);
            }
            h.text.setText(suggestion);
            if (!tv) {
                View.OnClickListener choose=v->{search.setText(suggestion,false);search.dismissDropDown();submitSearch(suggestion);};
                h.row.setOnClickListener(choose);h.text.setOnClickListener(choose);
                h.refine.setOnClickListener(v->{search.setText(suggestion,true);search.setSelection(search.length());search.requestFocus();showSearchSuggestions();});
            }
            return h.row;
        }
        private final Filter filter=new Filter(){
            protected FilterResults performFiltering(CharSequence constraint){String draft=constraint==null?"":constraint.toString();List<String> rows=new ArrayList<>();
                if(draft.isEmpty())rows.addAll(states.history("search_history"));else for(String name:names)if(LibrarySearch.matches(name,draft))rows.add(LibrarySearch.suggestion(name));
                FilterResults results=new FilterResults();results.values=rows;results.count=rows.size();return results;
            }
            @SuppressWarnings("unchecked") protected void publishResults(CharSequence constraint,FilterResults results){values=(List<String>)results.values;notifyDataSetChanged();}
        };
        public Filter getFilter(){return filter;}
    }
    private interface StringAction { void value(String value); }
    private void historyDialog(String key,String label,StringAction action) { List<String> values=states.history(key); if(values.isEmpty()){Ui.message(this,"No recent entries");return;} new AlertDialog.Builder(this).setTitle(label).setItems(values.toArray(new String[0]),(d,index) -> action.value(values.get(index))).setNegativeButton("Cancel",null).show(); }
    private void recentMedia() {
        List<String> values=states.history("recent_media"); if(values.isEmpty()){Ui.message(this,"No playback history");return;} String[] labels=new String[values.size()];
        for(int i=0;i<labels.length;i++)labels[i]=preferences.getString("media_title:"+values.get(i),values.get(i));
        new AlertDialog.Builder(this).setTitle("Playback history").setItems(labels,(d,index) -> launch(Uri.parse(values.get(index)),labels[index],"Auto",new ArrayList<>())).setNegativeButton("Cancel",null).show();
    }
    private Uri lastPlayedUri;
    private void playLast() {
        if(loading){Ui.message(this,"Loading videos…");return;}
        if(directoryBusy||recoveryNeeded()){Ui.message(this,"Finish folder recovery before starting playback");return;}
        int viewMode = states.libraryView();
        List<MediaItem> scope = LibraryPlanner.visibleScope(media, documentFolders, viewMode, folder, query);
        Map<Uri, PlaybackStateStore.MarkerState> scopeMarkers = states.readMarkerStates(scope);
        boolean globalOverride = !preferences.getBoolean("play_last_in_folder", true)
            && (!query.isEmpty() || viewMode == 1 || folder != null);
        Uri globalUri = globalOverride ? states.lastPlayedUri() : null;
        if (globalUri != null && !scopeMarkers.containsKey(globalUri)) {
            PlaybackStateStore.MarkerState gm = states.readMarkerState(globalUri);
            if (gm != PlaybackStateStore.MarkerState.EMPTY) {
                scopeMarkers = new HashMap<>(scopeMarkers);
                scopeMarkers.put(globalUri, gm);
            }
        }
        final Map<Uri, PlaybackStateStore.MarkerState> finalMarkers = scopeMarkers;
        LibraryPlanner.LastPlayedResolution res = LibraryPlanner.resolveLastPlayed(
            scope,
            uri -> { PlaybackStateStore.MarkerState v = finalMarkers.get(uri); return v == null ? PlaybackStateStore.MarkerState.EMPTY : v; },
            globalOverride, globalUri);
        lastPlayedItem = res.scopedItem;
        lastPlayedUri = res.candidateUri;
        lastPlayedThreshold = res.badgeThreshold;
        if(lastPlayedUri==null){Ui.message(this,"No video has been played yet");return;}
        String name=lastPlayedItem!=null && lastPlayedItem.uri.equals(lastPlayedUri)?lastPlayedItem.name:
            preferences.getString("media_title:"+lastPlayedUri,"Video");
        launch(lastPlayedUri,name,"Auto",new ArrayList<>());
    }
    private interface FileAction { void run() throws Exception; }
    private interface ItemAction { void run(MediaItem item) throws Exception; }
    private void fileBatch(List<MediaItem> items,String label,ItemAction action) {
        submitMutation(() -> {
            List<String> failures=new ArrayList<>(); int successes=0;
            for(MediaItem item:items)try { requireRepairedHistory(); action.run(item); successes++; }catch(Exception error) {
                if(error instanceof SecurityException) { runOnUiThread(() -> authorize(item,error,() -> action.run(item))); }
                else failures.add(item.name+": "+message(error));
            }
            final int completed=successes;
            runOnUiThread(() -> { if(destroyed)return; clearSelection(); refresh(); if(!failures.isEmpty())new AlertDialog.Builder(this).setTitle(label).setMessage(completed+" completed\n"+TextUtils.join("\n",failures)).setPositiveButton("OK",null).show(); });
        });
    }
    private void authorize(MediaItem item,Exception error,FileAction retry) {
        if(destroyed)return;
        permissionTasks.add(new PermissionTask(item,error,retry));
        if(protectedRetry==null)nextPermission();
    }
    private void nextPermission() {
        if(destroyed || protectedRetry!=null || permissionTasks.isEmpty())return;
        PermissionTask operation=permissionTasks.remove(); MediaItem item=operation.item; Exception error=operation.error;
        IntentSender sender=null;
        if(Build.VERSION.SDK_INT>=29 && error instanceof RecoverableSecurityException)sender=((RecoverableSecurityException)error).getUserAction().getActionIntent().getIntentSender();
        else if(Build.VERSION.SDK_INT>=30 && "media".equals(item.uri.getAuthority()))try { sender=MediaStore.createWriteRequest(getContentResolver(),Collections.singletonList(item.uri)).getIntentSender(); }catch(IllegalArgumentException ignored) { }
        if(sender==null){Ui.message(this,"Access denied. Grant access to a writable folder or enable all-file access.");nextPermission();return;}
        protectedRetry=operation.retry;
        try { startIntentSenderForResult(sender,WRITE_REQUEST,null,0,0,0); }catch(IntentSender.SendIntentException e){protectedRetry=null;Ui.message(this,message(e));nextPermission();}
    }
    private boolean submit(Runnable task) { if(destroyed)return false; try { workers.execute(task);return true; }catch(java.util.concurrent.RejectedExecutionException busy){Ui.message(this,"Not started because other file operations are still running. Wait, then retry manually.");return false;} }
    private boolean submitMutation(Runnable task) { return submit(() -> { synchronized(FILE_ACTION_LOCK) { if(!destroyed)task.run(); } }); }
    private void directorySubmissionFailed(String action) {
        if(destroyed)return;
        directoryBusy=false;loading=false;
        libraryWarning=action+" was not started; this request made no folder changes. Other file operations are still running. Wait, then Refresh and retry manually; finish any requested folder recovery first.";render();
    }
    private void requireRepairedHistory()throws java.io.IOException {
        if(new FolderRecoveryCoordinator(this).inspect().needsAttention())throw new java.io.IOException("Finish folder recovery before changing files");
        if(!states.repairPendingMigrations())throw new java.io.IOException("Saved file history must be repaired before another file operation");
    }
    private void prepareTransfer(List<MediaItem> sources,Uri destination,boolean move) {
        if(sources.size()!=1 || sources.get(0).file==null){transferBatch(sources,destination,move);return;}
        submit(() -> {
            try {
                MediaItem source=sources.get(0);
                LocalSubtitleRename.Plan family=LocalSubtitleRename.plan(source,source.file.getName());
                if(family.subtitles.isEmpty()){runOnUiThread(()->{if(!destroyed)transferBatch(sources,destination,move);});return;}
                LocalSubtitleTransfer.Plan videoOnly=LocalSubtitleTransfer.plan(family,false,destination,this);
                LocalSubtitleTransfer.Plan wholeFamily=LocalSubtitleTransfer.plan(family,true,destination,this);
                runOnUiThread(() -> {
                    if(destroyed)return;
                    LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
                    panel.setPadding(Ui.dp(this,24),Ui.dp(this,12),Ui.dp(this,24),Ui.dp(this,12));
                    CheckBox related=new CheckBox(this);related.setText((move?"Move":"Copy")+" nearby subtitles");related.setChecked(family.sharedOwners.isEmpty());panel.addView(related);
                    TextView names=Ui.text(this,"",14,Ui.textBody(this));panel.addView(names);
                    Runnable update=()->{
                        LocalSubtitleTransfer.Plan plan=related.isChecked()?wholeFamily:videoOnly;
                        StringBuilder detail=new StringBuilder("Confirmed files and destination names:\n");
                        for(LocalSubtitleRename.Entry entry:plan.entries)detail.append("\n").append(entry.source.name).append(" → ").append(plan.names.get(entry.source.name));
                        if(!family.sharedOwners.isEmpty())detail.append("\n\nSubtitles are also used by: ").append(TextUtils.join(", ",family.sharedOwners))
                            .append(move?". Moving them can stop those videos finding subtitles automatically.":". Copying leaves the originals available to those videos.");
                        names.setText(detail.toString());
                    };
                    related.setOnCheckedChangeListener((button,checked)->update.run());update.run();
                    ScrollView scroll=new ScrollView(this);scroll.addView(panel);
                    new AlertDialog.Builder(this).setTitle((move?"Move":"Copy")+" video and subtitles?").setView(scroll)
                        .setPositiveButton(move?"Move":"Copy",(dialog,which)->{
                            LocalSubtitleTransfer.Plan plan=related.isChecked()?wholeFamily:videoOnly;
                            List<MediaItem> confirmed=new ArrayList<>();for(LocalSubtitleRename.Entry entry:plan.entries)confirmed.add(entry.source);
                            transferBatch(confirmed,destination,move,plan);
                        }).setNegativeButton("Cancel",null).show();
                });
            }catch(Exception failure){runOnUiThread(()->{if(!destroyed)Ui.message(this,message(failure));});}
        });
    }
    private void transferBatch(List<MediaItem> sources,Uri destination,boolean move) {
        transferBatch(sources,destination,move,null);
    }
    private void transferBatch(List<MediaItem> sources,Uri destination,boolean move,LocalSubtitleTransfer.Plan family) {
        if(sources.isEmpty())return;
        if(fileTransfer!=null){Ui.message(this,"Wait for the current file operation");return;}
        final Cancellation token=fileTransfer=new Cancellation();
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(Ui.dp(this,24),Ui.dp(this,12),Ui.dp(this,24),Ui.dp(this,12));
        TextView detail=Ui.text(this,"Preparing files…",14,Ui.textBody(this));panel.addView(detail);
        ProgressBar progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(1000);panel.addView(progress);
        final AlertDialog dialog=fileTransferDialog=new AlertDialog.Builder(this).setTitle(move?"Move":"Copy").setView(panel)
            .setNegativeButton("Cancel",null).setOnCancelListener(d -> token.cancel()).create();
        dialog.setCanceledOnTouchOutside(false);dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            token.cancel();detail.setText("Cancelling…");dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
        });
        boolean scheduled=submitMutation(() -> {
            List<String> failures=new ArrayList<>();int successes=0;
            if(family!=null)try {
                final long[] lastUpdate={0};
                LocalSubtitleTransfer.Outcome result=LocalSubtitleTransfer.execute(family,move,repository,states,token,(item,completed,total,bytes)->{
                    long now=android.os.SystemClock.elapsedRealtime();if(now-lastUpdate[0]<100&&bytes<item.size)return;lastUpdate[0]=now;
                    runOnUiThread(()->{
                        if(destroyed||fileTransfer!=token||token.isCancelled())return;
                        detail.setText(item.name+"\n"+completed+" of "+total+" completed\n"+Ui.size(bytes)+" copied");
                        progress.setIndeterminate(item.size<=0);if(item.size>0)progress.setProgress((int)Math.min(1000,bytes*1000.0/item.size));
                    });
                });
                successes=result.completed;failures.addAll(result.failures);
                for(Uri fresh:result.copied.values())invalidateMedia(fresh);
                for(Uri old:result.moved.keySet())invalidateMedia(old);
                for(LocalSubtitleTransfer.PendingRemoval pending:result.pending)
                    if(pending.cause instanceof SecurityException&&!token.isCancelled())runOnUiThread(()->{
                        if(!destroyed)authorize(pending.source,pending.cause,()->{
                            if(!LocalSubtitleTransfer.retryRemoval(pending,result.videoUri,repository,states))throw new java.io.IOException("Source removed, but saved playback state or history needs repair");
                            invalidateMedia(pending.source.uri);
                        });
                    });
            }catch(Exception failure){failures.add(message(failure));}
            else for(MediaItem source:sources) {
                if(token.isCancelled())break;
                MediaItem item=source.file==null && "Media".equals(source.parent)?repository.describe(source.uri):source;final int completed=successes;
                final long[] lastUpdate={0};
                MediaRepository.TransferProgress update=bytes -> {
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(now-lastUpdate[0]<100 && bytes<item.size)return;lastUpdate[0]=now;
                    runOnUiThread(() -> {
                        if(destroyed || fileTransfer!=token || token.isCancelled())return;
                        detail.setText(item.name+"\n"+completed+" of "+sources.size()+" completed\n"+Ui.size(bytes)+" copied");
                        progress.setIndeterminate(item.size<=0);
                        if(item.size>0)progress.setProgress((int)Math.min(1000,bytes*1000.0/item.size));
                    });
                };
                final MediaRepository.MoveProof removal;
                try {
                    removal = move ? repository.prepareMove(item, update) : null;
                } catch (Exception failure) {
                    failures.add(item.name+": "+message(failure));
                    continue;
                }
                try {
                    requireRepairedHistory();
                    Uri next=repository.copyTo(item,destination,false,token,move ? removal : update);
                    invalidateMedia(next);
                    if(!states.remove(next))throw new java.io.IOException("Copy completed at "+next+", but old destination state or history could not be cleared; source was kept");
                    if(move)removal.remove(next,token);
                    if(move && !states.remap(item.uri,next,Collections.<Uri,Uri>emptyMap(),repository.describe(next).name))throw new java.io.IOException("Moved to "+next+", but saved playback state or history could not be updated");
                    if(move)invalidateMedia(item.uri);
                    successes++;
                }catch(MediaRepository.MoveSourceException partial) {
                    failures.add(item.name+": "+message(partial));
                    if(partial.getCause() instanceof SecurityException && !token.isCancelled())runOnUiThread(() -> {
                        if(!destroyed)authorize(item,(Exception)partial.getCause(),() -> {
                            requireRepairedHistory();
                            removal.remove(partial.destination,new Cancellation());
                            if(!states.remap(item.uri,partial.destination,Collections.<Uri,Uri>emptyMap(),repository.describe(partial.destination).name))throw new java.io.IOException("Saved playback state or history could not be updated");
                            invalidateMedia(item.uri);
                        });
                    });
                }catch(MediaRepository.TransferCleanupException cleanup) {
                    failures.add(item.name+": "+message(cleanup));
                }catch(Exception failure) {
                    if(!token.isCancelled())failures.add(item.name+": "+message(failure));
                }
            }
            final int completed=successes;final boolean cancelled=token.isCancelled();
            runOnUiThread(() -> {
                if(fileTransfer==token){fileTransfer=null;fileTransferDialog=null;}
                if(destroyed)return;dialog.dismiss();clearSelection();refresh();
                if(cancelled || !failures.isEmpty())new AlertDialog.Builder(this).setTitle(move?"Move":"Copy")
                    .setMessage(completed+" of "+sources.size()+" completed"+(cancelled?"\nCancelled. Completed files were kept.":"")
                        +(failures.isEmpty()?"":"\n"+TextUtils.join("\n",failures))).setPositiveButton("OK",null).show();
            });
        });
        if(!scheduled){dialog.dismiss();fileTransfer=null;fileTransferDialog=null;}
    }
    private void prepareDelete(List<MediaItem> items) {
        if(items.size()!=1 || items.get(0).file==null) {
            new AlertDialog.Builder(this).setTitle("Delete "+items.size()+" video(s)?").setMessage("The selected files will be deleted.")
                .setPositiveButton("Delete",(d,w)->fileBatch(items,"Delete",item->{repository.delete(item);invalidateMedia(item.uri);if(!states.remove(item.uri))throw new java.io.IOException("File deleted, but saved playback state or history could not be cleared");}))
                .setNegativeButton("Cancel",null).show();return;
        }
        MediaItem item=items.get(0);
        submit(() -> {
            try {
                LocalSubtitleRename.Plan plan=LocalSubtitleRename.plan(item,item.file.getName());
                runOnUiThread(() -> {
                    if(destroyed)return;
                    LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
                    panel.setPadding(Ui.dp(this,24),Ui.dp(this,12),Ui.dp(this,24),Ui.dp(this,12));
                    CheckBox related=new CheckBox(this);related.setText("Delete nearby subtitles");
                    related.setChecked(preferences.getBoolean("delete_subtitle_files_together",true)&&plan.sharedOwners.isEmpty());
                    if(!plan.subtitles.isEmpty())panel.addView(related);
                    StringBuilder names=new StringBuilder("The confirmed files will be permanently deleted.\n\n"+item.name);
                    for(LocalSubtitleRename.Entry entry:plan.subtitles)names.append("\n").append(entry.source.name);
                    if(!plan.sharedOwners.isEmpty())names.append("\n\nSubtitles are also used by: ").append(TextUtils.join(", ",plan.sharedOwners))
                        .append(". Deleting these subtitles removes them from those videos too.");
                    panel.addView(Ui.text(this,names.toString(),14,Ui.textBody(this)));ScrollView scroll=new ScrollView(this);scroll.addView(panel);
                    new AlertDialog.Builder(this).setTitle(plan.subtitles.isEmpty()?"Delete video?":"Delete video and subtitles?").setView(scroll)
                        .setPositiveButton("Delete",(d,w)->deleteFamily(plan,!plan.subtitles.isEmpty()&&related.isChecked())).setNegativeButton("Cancel",null).show();
                });
            }catch(Exception failure){runOnUiThread(() -> {if(!destroyed)Ui.message(this,message(failure));});}
        });
    }
    private void deleteFamily(LocalSubtitleRename.Plan plan,boolean include) {
        fileBatch(Collections.singletonList(plan.video.source),"Delete",source -> {
            LocalSubtitleDelete.Outcome result=LocalSubtitleDelete.execute(plan,include,repository,states);
            for(Uri uri:result.deleted)invalidateMedia(uri);
            if(!result.failures.isEmpty())throw new java.io.IOException(result.deleted.size()+" of "+result.total+" files deleted\n"+TextUtils.join("\n",result.failures));
        });
    }
    private long readNavigationGeneration() {try{return DirectoryRenameCoordinator.navigationGeneration(preferences);}catch(ClassCastException malformed){return -1;}}
    private void syncNavigation() {
        long current=readNavigationGeneration();if(current==navigationGeneration)return;navigationGeneration=current;
        folder=null;folderTrail.clear();clearSelection();pendingSources.clear();rowMarkers.clear();lastPlayedItem=null;lastPlayedUri=null;
    }
    private void beginDirectoryWork() {
        dismissMenu(false);
        sortMetadata.cancel();
        directoryBusy=true;if(scan!=null)scan.cancel();if(scanTask!=null)scanTask.cancel(true);
        for(Cancellation token:thumbnailRequests)token.cancel();thumbnailRequests.clear();
        media.clear();rows.clear();rowMarkers.clear();documentFolders=DocumentFolders.empty();clearSelection();
        loading=false;libraryWarning="Checking folder operation…";render();
    }
    private void endDirectoryWork(DirectoryRenameCoordinator.Outcome outcome,FolderDeleteExecutor.Result deleted,FolderRecoveryCoordinator.Snapshot snapshot,String failure,boolean explicit) {
        if(destroyed)return;directoryBusy=false;directoryReady=true;folderRecovery=snapshot;syncNavigation();
        if(recoveryNeeded()) {
            libraryWarning="Folder recovery needs attention"+(failure==null?"":": "+failure);
            if(snapshot!=null&&snapshot.deletion!=null)libraryWarning+="\n"+snapshot.deletion.folder;
            else if(snapshot!=null&&snapshot.rename!=null)libraryWarning+="\n"+snapshot.rename.source+"\n→ "+snapshot.rename.destination;
            render();if(explicit)showFolderRecovery(snapshot,failure);
            return;
        }
        libraryWarning="";
        refresh();
        if(failure!=null)Ui.message(this,failure);
        else if(deleted!=null)showDeleteResult(deleted);
        else if(outcome!=null&&outcome.kind==DirectoryRenameCoordinator.Kind.REFUSED)
            new AlertDialog.Builder(this).setTitle("Folder rename unavailable").setMessage("This storage refused the required atomic no-overwrite rename (error "+outcome.errno+"). The folder and saved playback data were left unchanged.").setPositiveButton("OK",null).show();
        else if(explicit&&outcome!=null&&outcome.kind==DirectoryRenameCoordinator.Kind.COMPLETED)Ui.message(this,"Folder recovery completed");
    }
    private void recoverDirectory(boolean explicit) {
        if(directoryBusy||destroyed)return;
        if(FolderTransfer.isRunning()){directoryReady=false;libraryWarning="Folder Copy/Move in progress…";render();return;}
        beginDirectoryWork();
        if(!submit(()->{
            FolderRecoveryCoordinator coordinator=new FolderRecoveryCoordinator(this);FolderRecoveryCoordinator.Outcome outcome=null;String failure=null;
            FolderTransfer.Result recoveredTransfer=null;
            try{
                if(FolderTransfer.recoveryPending(this))recoveredTransfer=FolderTransfer.recover(this,new Cancellation(),null);
                outcome=coordinator.recover();if(!states.repairPendingMigrations())failure="Saved file history still needs repair";
            }
            catch(Exception error){failure=message(error);}
            final FolderRecoveryCoordinator.Outcome result=outcome;final String error=failure;final FolderRecoveryCoordinator.Snapshot snapshot=coordinator.inspect();
            final FolderTransfer.Result transfer=recoveredTransfer;
            runOnUiThread(()->{
                endDirectoryWork(result==null?null:result.rename,result==null?null:result.deletion,snapshot,error,explicit);
                if(!destroyed&&transfer!=null&&transfer.needsReview())showMoveReview(transfer);
            });
        })){directoryBusy=false;directoryReady=false;libraryWarning="Wait for the current operation, then retry folder recovery";render();}
    }
    private void showMoveReview(FolderTransfer.Result transfer) {
        StringBuilder text=new StringBuilder("Copied to ").append(transfer.destination)
                .append("\nSome source items were kept or were already missing. Check both folders before making further changes.");
        int shown=0;
        for(String warning:transfer.warnings){
            if(shown++==20){text.append("\n\nShowing the first 20 of ").append(transfer.warnings.size()).append(" warnings.");break;}
            text.append("\n\n").append(warning);
        }
        showRecoveryText("Move needs review",text.toString());
    }
    private static String deleteStatus(FolderDeleteJournal.Status status){switch(status){case REMOVED:return "Deleted";case ABSENT:return "Absent after interruption";case KEPT:return "Kept";case PENDING:return "Not started";case INFLIGHT:return "Outcome needs checking";case UNVERIFIED:return "Removal could not be verified";default:return "File or saved identity changed";}}
    private void appendDeleteEntries(StringBuilder text,List<FolderDeleteJournal.Entry> entries){
        int shown=0;for(FolderDeleteJournal.Entry entry:entries){if(shown++==200){text.append("\n\nShowing the first 200 of ").append(entries.size()).append(" files.");break;}text.append("\n\n").append(deleteStatus(entry.status)).append(entry.errno==0?"":" (storage error "+entry.errno+")").append("\n").append(entry.path);}
    }
    private void showRecoveryText(String title,String text){TextView body=Ui.text(this,text,14,Ui.textBody(this));body.setTextIsSelectable(!Ui.isTelevision(this));body.setPadding(Ui.dp(this,24),Ui.dp(this,16),Ui.dp(this,24),Ui.dp(this,16));ScrollView scroll=new ScrollView(this);scroll.setFocusable(true);scroll.addView(body);new AlertDialog.Builder(this).setTitle(title).setView(scroll).setPositiveButton("OK",null).show();}
    private void showFolderRecovery(FolderRecoveryCoordinator.Snapshot snapshot,String failure){
        StringBuilder text=new StringBuilder(failure==null?"Folder recovery is waiting for attention.":failure);
        if(snapshot!=null){if(!snapshot.problem.isEmpty())text.append("\n\n").append(snapshot.problem);
            if(snapshot.cleanupPending&&!snapshot.pending())text.append("\n\nSaved folder completion needs repair. The record is retained, and file changes remain blocked until recovery succeeds.");
            if(snapshot.rename!=null)text.append("\n\n").append(snapshot.rename.source).append("\n→ ").append(snapshot.rename.destination);
            if(snapshot.deletion!=null){text.append("\n\n").append(snapshot.deletion.folder);appendDeleteEntries(text,snapshot.deletion.entries);}
            if(snapshot.unverified())text.append("\n\nA removal was not verified. Retry cannot approve it or release playback protection. The saved record is retained for investigation.");
        }
        text.append("\n\nRecovery checks the current files and saved library data. It never repeats a deletion or folder move. Restore missing storage access before retrying.");showRecoveryText("Folder recovery",text.toString());
    }
    private void showDeleteResult(FolderDeleteExecutor.Result result){int removed=0,kept=0;for(FolderDeleteJournal.Entry e:result.entries){if(e.removed())removed++;else kept++;}StringBuilder text=new StringBuilder(removed+" files absent or deleted; "+kept+" kept.\n"+(result.recovered?"Files that had not started were kept. No deletion was repeated.":"Kept files remain in place. Recovery will not repeat a deletion."));appendDeleteEntries(text,result.entries);showRecoveryText(result.recovered?"Interrupted deletion recovered":"Folder deletion finished",text.toString());}
    private boolean canDeleteFolder(){return selected.isEmpty()&&selectedFolders.size()==1&&selectedFolders.iterator().next().startsWith("/");}
    private boolean canTransferFolder(){return selected.isEmpty()&&selectedFolders.size()==1&&selectedFolders.iterator().next().startsWith("/");}
    private void chooseFolderTransfer(boolean move){
        if(!canTransferFolder()||directoryBusy||loading)return;
        if(fileTransfer!=null||folderDeletion!=null||!pendingSources.isEmpty()||pendingFolderSource!=null){Ui.message(this,"Finish the pending file action first");return;}
        pendingFolderSource=selectedFolders.iterator().next();pendingFolderMove=move;
        picker(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),move?PICK_FOLDER_MOVE:PICK_FOLDER_COPY);
    }
    private void prepareFolderTransfer(String source,Uri destination,boolean move){
        if(source==null)return;
        pendingFolderSource=null;
        final Cancellation token=fileTransfer=new Cancellation();
        if(!submit(()->{
            FolderTransfer.Proposal prepared=null;String failure=null;
            try{prepared=FolderTransfer.prepare(this,source,destination,move,token);}catch(Exception error){failure=message(error);}
            final FolderTransfer.Proposal proposal=prepared;final String error=failure;
            runOnUiThread(()->{
                if(fileTransfer==token)fileTransfer=null;
                if(destroyed||token.isCancelled())return;
                if(error!=null){new AlertDialog.Builder(this).setTitle("Folder transfer unavailable").setMessage(error).setPositiveButton("OK",null).show();return;}
                new AlertDialog.Builder(this).setTitle(move?"Move entire folder?":"Copy entire folder?")
                    .setMessage(proposal.source+"\n→ "+destination+"\n\n"+proposal.files+" files, "+proposal.directories+" subfolders, "+Ui.size(proposal.bytes)+".\n\nFiles are staged and verified before publication. A numbered folder name is chosen if the original name is occupied. Existing files are never overwritten."+(move?"\n\nEach source file is removed only after its copy is verified.":"")
                    ).setNegativeButton("Cancel",null).setPositiveButton(move?"Move":"Copy",(dialog,which)->executeFolderTransfer(proposal)).show();
            });
        })){fileTransfer=null;token.cancel();}
    }
    private void executeFolderTransfer(FolderTransfer.Proposal proposal){
        if(directoryBusy||destroyed)return;
        if(FolderTransfer.isRunning()){Ui.message(this,"Another folder Copy/Move is already running");return;}
        beginDirectoryWork();
        final Cancellation token=fileTransfer=new Cancellation();
        AlertDialog progress=new AlertDialog.Builder(this).setTitle(proposal.move?"Moving folder":"Copying folder").setMessage("Preparing verified transfer…").setNegativeButton("Stop",null).setCancelable(false).create();fileTransferDialog=progress;progress.show();
        progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v->{token.cancel();progress.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);progress.setMessage("Stopping safely; recovery will finish or retain verified outputs…");});
        if(!submit(()->{
            FolderTransfer.Result result=null;String failure=null;
            try{result=proposal.execute(this,token,(completed,total,bytes,name)->runOnUiThread(()->{if(!destroyed)progress.setMessage(completed+" / "+total+" files\n"+name);}));}catch(Exception error){failure=message(error);}
            final FolderTransfer.Result completed=result;final String error=failure;final FolderRecoveryCoordinator.Snapshot snapshot=new FolderRecoveryCoordinator(this).inspect();
            runOnUiThread(()->{
                if(fileTransferDialog==progress)fileTransferDialog=null;progress.dismiss();if(fileTransfer==token)fileTransfer=null;
                endDirectoryWork(null,null,snapshot,error,true);
                if(error==null&&completed!=null){clearSelection();if(completed.needsReview())showMoveReview(completed);else Ui.message(this,(completed.move?"Folder moved: ":"Folder copied: ")+completed.destination);}
            });
        })){progress.dismiss();fileTransferDialog=null;fileTransfer=null;token.cancel();directorySubmissionFailed("Folder Copy/Move");}
    }
    private boolean sameDeleteSelection(String path,int view){return canDeleteFolder()&&selectedFolders.contains(path)&&states.libraryView()==view&&query.isEmpty()&&!loading&&!directoryBusy;}
    private void prepareFolderDelete(){
        if(!canDeleteFolder()||!directoryReady||directoryBusy||loading||destroyed)return;
        if(!query.isEmpty()){Ui.message(this,"Clear the search before deleting a folder");return;}
        if(folderDeletion!=null||fileTransfer!=null||!pendingSources.isEmpty()||protectedRetry!=null||!permissionTasks.isEmpty()){Ui.message(this,"Finish the pending file action first");return;}
        final String path=selectedFolders.iterator().next();final int view=states.libraryView();final long generation=++folderDeleteGeneration;final Cancellation token=folderDeletion=new Cancellation();
        if(!submit(()->{
            FolderDeleteConfirmation prepared=null;String failure=null;
            try{prepared=FolderDeleteConfirmation.prepare(this,path,view,token);}catch(Exception error){failure=message(error);}
            final FolderDeleteConfirmation confirmation=prepared;final String error=failure;
            runOnUiThread(()->{
                if(destroyed||token.isCancelled()||generation!=folderDeleteGeneration||!sameDeleteSelection(path,view)){if(folderDeletion==token)folderDeletion=null;token.cancel();return;}
                if(error!=null){folderDeletion=null;token.cancel();new AlertDialog.Builder(this).setTitle("Folder deletion unavailable").setMessage(error).setPositiveButton("OK",null).show();return;}
                showFolderDeleteConfirmation(confirmation,token,view,generation);
            });
        })){folderDeletion=null;token.cancel();}
    }
    private void showFolderDeleteConfirmation(FolderDeleteConfirmation confirmation,Cancellation token,int view,long generation){
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(Ui.dp(this,24),Ui.dp(this,12),Ui.dp(this,24),Ui.dp(this,12));
        CheckBox related=new CheckBox(this);related.setText("Delete nearby subtitles");related.setChecked(preferences.getBoolean("delete_subtitle_files_together",true));
        boolean hasSubtitles=confirmation.withSubtitles.plan.subtitles>0||!confirmation.withSubtitles.plan.sharedSubtitles.isEmpty();if(hasSubtitles)panel.addView(related);
        TextView detail=Ui.text(this,"",14,Ui.textBody(this));detail.setTextIsSelectable(!Ui.isTelevision(this));panel.addView(detail);
        Runnable update=()->{FolderDeletePlan plan=confirmation.choose(hasSubtitles&&related.isChecked()).plan;
            StringBuilder text=new StringBuilder(plan.folder+"\n\n"+plan.videos+" videos, "+plan.subtitles+" subtitles, "+Ui.size(plan.bytes)+".\n"+(plan.recursive?"Including subfolders.":"Direct files only; subfolders stay untouched.")+"\nThese files will be permanently deleted. Other files and all folders stay in place.\n");
            for(FolderDeletePlan.Entry entry:plan.entries)text.append("\n").append(entry.role==FolderDeletePlan.Role.VIDEO?"Video: ":"Subtitle: ").append(entry.path.substring(plan.folder.length()+1));
            if(!confirmation.withSubtitles.plan.sharedSubtitles.isEmpty()){text.append("\n\nShared subtitles kept:");for(Map.Entry<String,List<String>> shared:confirmation.withSubtitles.plan.sharedSubtitles.entrySet())text.append("\n").append(shared.getKey()).append("\nAlso used by: ").append(TextUtils.join(", ",shared.getValue()));}
            detail.setText(text.toString());};related.setOnCheckedChangeListener((button,checked)->update.run());update.run();ScrollView scroll=new ScrollView(this);scroll.addView(panel);
        final AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Delete folder videos?").setView(scroll).setNegativeButton("Cancel",null).setPositiveButton("Delete",null).create();folderDeleteDialog=dialog;
        dialog.setOnDismissListener(d->{if(folderDeleteDialog==dialog)folderDeleteDialog=null;if(folderDeletion==token&&!directoryBusy){folderDeletion=null;token.cancel();}});dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            if(token.isCancelled()||generation!=folderDeleteGeneration||!sameDeleteSelection(confirmation.folder,view)){dialog.dismiss();Ui.message(this,"Folder selection changed; confirm the files again");return;}
            boolean include=hasSubtitles&&related.isChecked();dialog.setOnDismissListener(null);folderDeleteDialog=null;dialog.dismiss();executeFolderDelete(confirmation,include,token);
        });
    }
    private void executeFolderDelete(FolderDeleteConfirmation confirmation,boolean include,Cancellation token){
        beginDirectoryWork();libraryWarning="Deleting confirmed files…";render();
        AlertDialog progress=new AlertDialog.Builder(this).setTitle("Deleting folder videos").setMessage("Stopping keeps files that have not started. The current file may finish first.").setNegativeButton("Stop",null).setCancelable(false).create();folderDeleteDialog=progress;progress.show();
        progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v->{token.cancel();progress.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);progress.setMessage("Stopping after the current file…");});
        if(!submit(()->{FolderDeleteExecutor.Result result=null;String failure=null;
            try{result=confirmation.execute(include,token);for(FolderDeleteJournal.Entry entry:result.entries)if(entry.removed())for(String uri:entry.aliases)invalidateMedia(Uri.parse(uri));}catch(Exception error){failure=message(error);}
            final FolderDeleteExecutor.Result deleted=result;final String error=failure;final FolderRecoveryCoordinator.Snapshot snapshot=new FolderRecoveryCoordinator(this).inspect();
            runOnUiThread(()->{if(folderDeleteDialog==progress)folderDeleteDialog=null;progress.dismiss();if(folderDeletion==token)folderDeletion=null;endDirectoryWork(null,deleted,snapshot,error,true);});
        })){progress.dismiss();folderDeleteDialog=null;folderDeletion=null;token.cancel();directorySubmissionFailed("Folder deletion");}
    }
    private boolean canRenameFolder() {
        return selected.isEmpty()&&selectedFolders.size()==1&&selectedFolders.iterator().next().startsWith("/");
    }
    private void prepareFolderRename() {
        if(!canRenameFolder())return;
        if(folderDeletion!=null||fileTransfer!=null||!pendingSources.isEmpty()||protectedRetry!=null||!permissionTasks.isEmpty()){Ui.message(this,"Finish the pending file action first");return;}
        String source=selectedFolders.iterator().next();
        Ui.input(this,"Rename folder",new File(source).getName(),android.text.InputType.TYPE_CLASS_TEXT,value->{
            submit(()->{try{
                requireRepairedHistory();
                DirectoryRenamePlan plan=DirectoryRenamePlan.prepare(new DirectoryRenameJournal.AndroidObserver(),source,value.trim(),Collections.singletonList(Environment.getExternalStorageDirectory().getCanonicalPath()),DirectoryRenamePlan.Limits.DEFAULT);
                DirectoryMutationGuard.Observation observation=new DirectoryRenameCoordinator(this).inspect(plan);
                runOnUiThread(()->{if(!destroyed)new AlertDialog.Builder(this).setTitle("Rename entire folder?")
                    .setMessage(plan.source+"\n→ "+plan.destination+"\n\n"+plan.files+" files, "+plan.directories+" folders, "+Ui.size(plan.fileBytes)+". All contents move, including hidden and unrecognized files. The operation requires atomic no-overwrite support; unsupported storage will be refused.")
                    .setNegativeButton("Cancel",null).setPositiveButton("Rename",(dialog,which)->executeFolderRename(plan,observation)).show();});
            }catch(Exception error){runOnUiThread(()->{if(!destroyed)new AlertDialog.Builder(this).setTitle("Folder rename unavailable").setMessage(message(error)).setPositiveButton("OK",null).show();});}});
        });
    }
    private void executeFolderRename(DirectoryRenamePlan plan,DirectoryMutationGuard.Observation observation) {
        if(directoryBusy||destroyed)return;beginDirectoryWork();
        if(!submit(()->{DirectoryRenameCoordinator.Outcome outcome=null;String failure=null;
            try{outcome=new DirectoryRenameCoordinator(this).execute(plan,observation);}catch(Exception error){failure=message(error);}
            final DirectoryRenameCoordinator.Outcome result=outcome;final String error=failure;final FolderRecoveryCoordinator.Snapshot snapshot=new FolderRecoveryCoordinator(this).inspect();runOnUiThread(()->endDirectoryWork(result,null,snapshot,error,true));
        })){directorySubmissionFailed("Folder rename");}
    }
    private void prepareRename(MediaItem item,String name) {
        if(item.file==null) {
            fileBatch(Collections.singletonList(item),"Rename",source -> {
                Uri next=repository.rename(source,name);invalidateMedia(source.uri);invalidateMedia(next);
                if(!states.remap(source.uri,next,Collections.<Uri,Uri>emptyMap(),repository.describe(next).name))
                    throw new java.io.IOException("Renamed to "+next+", but saved playback state or history could not be updated");
            });return;
        }
        submit(() -> {
            try {
                final String audioUri=states.read(item.uri).externalAudioUri;
                LocalSubtitleRename.Plan plan=LocalSubtitleRename.plan(item,name,audioUri);
                runOnUiThread(() -> {
                    if(destroyed)return;
                    if(plan.subtitles.isEmpty()){renameFamily(plan,false);return;}
                    LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
                    panel.setPadding(Ui.dp(this,24),Ui.dp(this,12),Ui.dp(this,24),Ui.dp(this,12));
                    CheckBox related=new CheckBox(this);related.setText("Rename matching subtitles and attached audio");related.setChecked(plan.sharedOwners.isEmpty() && audioUri==null);panel.addView(related);
                    StringBuilder names=new StringBuilder(item.name+" → "+name);
                    for(LocalSubtitleRename.Entry entry:plan.subtitles)names.append("\n").append(entry.source.name).append(" → ").append(entry.targetName);
                    if(!plan.sharedOwners.isEmpty())names.append("\n\nSubtitles are also used by: ").append(TextUtils.join(", ",plan.sharedOwners))
                        .append(". Changing these names can stop those videos finding subtitles automatically.");
                    TextView detail=Ui.text(this,names.toString(),14,Ui.textBody(this));panel.addView(detail);
                    ScrollView scroll=new ScrollView(this);scroll.addView(panel);
                    new AlertDialog.Builder(this).setTitle("Rename video and related files?").setView(scroll)
                        .setPositiveButton("Rename",(d,w)->renameFamily(plan,related.isChecked())).setNegativeButton("Cancel",null).show();
                });
            }catch(Exception failure){runOnUiThread(() -> {if(!destroyed)Ui.message(this,message(failure));});}
        });
    }
    private void renameFamily(LocalSubtitleRename.Plan plan,boolean include) {
        fileBatch(Collections.singletonList(plan.video.source),"Rename",source -> {
            LocalSubtitleRename.Outcome result=LocalSubtitleRename.execute(plan,include,repository,states);
            for(Map.Entry<Uri,Uri> change:result.renamed.entrySet()){invalidateMedia(change.getKey());invalidateMedia(change.getValue());}
            if(!result.failures.isEmpty())throw new java.io.IOException(result.completed+" of "+result.total+" files renamed\n"+TextUtils.join("\n",result.failures));
        });
    }
    private void selectionProperties() {
        List<MediaItem> items=expandedSelection();
        if(selectedFolders.isEmpty() && items.size()==1){properties(items.get(0));return;}
        if(items.isEmpty() && selectedFolders.isEmpty())return;
        final String path=selected.isEmpty() && selectedFolders.size()==1?selectedFolders.iterator().next():null;
        long bytes=0;Set<String> descendants=new HashSet<>();
        for(MediaItem item:items){
            bytes=Long.MAX_VALUE-bytes<item.size?Long.MAX_VALUE:bytes+item.size;
            if(path!=null && states.libraryView()==1 && treeChild(path,item.parent)!=null)descendants.add(item.parent);
        }
        final long total=bytes;final int videos=items.size(),folders=descendants.size();
        // Use the same frozen represented-media scope as playback and sharing.
        // A directory's unrelated documents and intermediate-only parents are not counted.
        submit(() -> {
            long modified=0;if(path!=null)try{modified=new File(path).lastModified();}catch(SecurityException ignored){}
            final String date=modified>0?android.text.format.DateUtils.formatDateTime(this,modified,21):"Unknown";
            runOnUiThread(() -> {
                if(destroyed)return;
                LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
                panel.setPadding(Ui.dp(this,24),Ui.dp(this,12),Ui.dp(this,24),0);
                if(path!=null){TextView group=Ui.text(this,"Folder",16,Ui.textSecondary(this));group.setPadding(0,0,0,Ui.dp(this,12));panel.addView(group);}
                TableLayout table=new TableLayout(this);table.setColumnStretchable(1,true);table.setColumnShrinkable(1,true);panel.addView(table);
                if(path!=null){propertyRow(table,"Location",path);propertyRow(table,"Date",date);}
                String exact=java.text.NumberFormat.getIntegerInstance().format(total)+" bytes";
                propertyRow(table,"Total size",total<1024?exact:android.text.format.Formatter.formatShortFileSize(this,total)+" ("+exact+")");
                propertyRow(table,"Contains",videos+(videos==1?" video":" videos")+(folders>0?", "+folders+(folders==1?" folder":" folders"):""));
                ScrollView scroll=new ScrollView(this);scroll.addView(panel);
                new AlertDialog.Builder(this).setTitle(path==null?"Properties":folderLabel(path)).setView(scroll).setPositiveButton("Okay",null).show();
            });
        });
    }
    private void propertyRow(TableLayout table,String label,String value) {
        TableRow row=new TableRow(this);TextView caption=Ui.text(this,label,14,Ui.textSecondary(this)),detail=Ui.text(this,value,14,Ui.textBody(this));
        caption.setPadding(0,0,Ui.dp(this,16),Ui.dp(this,12));detail.setPadding(0,0,0,Ui.dp(this,12));detail.setTextIsSelectable(!Ui.isTelevision(this));
        row.addView(caption);row.addView(detail);table.addView(row);
    }
    private void properties(MediaItem item) {
        cancelProperties();
        final Cancellation token = propertiesRequest = new Cancellation();
        final AlertDialog loadingDialog = new AlertDialog.Builder(this)
            .setTitle(item.name)
            .setMessage("Loading properties…")
            .setNegativeButton("Cancel", (d, w) -> token.cancel())
            .setOnCancelListener(d -> token.cancel())
            .create();
        propertiesDialog = loadingDialog;
        loadingDialog.show();
        propertiesExecutor.execute(() -> {
            MediaItem observed = item;
            io.github.kvelzer.mpvtv.core.MediaDetails details = io.github.kvelzer.mpvtv.core.MediaDetails.unavailable();
            io.github.kvelzer.mpvtv.core.LibraryFileSnapshot localBefore =
                io.github.kvelzer.mpvtv.core.LibraryFileSnapshot.observe(this,item,token);
            try {
                if (token.isCancelled()) return;
                observed = repository.describe(item.uri);
                details = io.github.kvelzer.mpvtv.player.MpvEngine.readDetails(this,item.uri,item.file,token::isCancelled);
                MediaItem after = repository.describe(item.uri);
                if (after.size != observed.size || after.modifiedMs != observed.modifiedMs || !after.name.equals(observed.name))
                    details = io.github.kvelzer.mpvtv.core.MediaDetails.unavailable();
            } catch (Exception unreadable) { /* Preserve the known identity; unavailable fields stay explicit. */ }
            io.github.kvelzer.mpvtv.core.LibraryFileSnapshot localAfter =
                io.github.kvelzer.mpvtv.core.LibraryFileSnapshot.observe(this,item,token);
            final io.github.kvelzer.mpvtv.core.LibraryFileSnapshot localHeader =
                localBefore != null && localBefore.sameObservation(localAfter) ? localAfter : null;
            final MediaItem snapshot = observed;
            final io.github.kvelzer.mpvtv.core.MediaDetails result = details;
            runOnUiThread(() -> {
                if (loadingDialog.isShowing()) try { loadingDialog.dismiss(); } catch (Exception ignored) {}
                if (propertiesDialog == loadingDialog) propertiesDialog = null;
                if (destroyed || isFinishing() || token.isCancelled() || propertiesRequest != token
                    || !selectedFolders.isEmpty() || selected.size()!=1 || !selected.contains(item.uri)) return;
                AlertDialog dialog = MediaPropertiesDialog.create(this,snapshot,result,states.read(item.uri),localHeader);
                propertiesDialog = dialog;
                dialog.setOnDismissListener(d -> { token.cancel(); if (propertiesRequest == token) propertiesRequest = null; if (propertiesDialog == dialog) propertiesDialog = null; });
                dialog.show();
            });
        });
    }
    private void cancelProperties() {
        if (propertiesRequest != null) { propertiesRequest.cancel(); propertiesRequest = null; }
        if (propertiesDialog != null) { propertiesDialog.dismiss(); propertiesDialog = null; }
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request==WRITE_REQUEST){
            FileAction retry=protectedRetry;protectedRetry=null;
            if(result==RESULT_OK && retry!=null){
                boolean scheduled=submitMutation(() -> { try{requireRepairedHistory();retry.run();runOnUiThread(this::refresh);}catch(Exception error){runOnUiThread(() -> {if(!destroyed)Ui.message(this,message(error));});}finally{runOnUiThread(this::nextPermission);} });
                // submit reports the unstarted action and manual retry; keep later requests FIFO.
                if(!scheduled)nextPermission();
            }else nextPermission();
            return;
        }
        // A picker result consumes its pending sources, including cancellation or
        // malformed success. Keep a local copy for a valid destination only.
        ArrayList<MediaItem> sources=request==PICK_COPY || request==PICK_MOVE?new ArrayList<>(pendingSources):null;
        if(sources!=null)pendingSources.clear();
        boolean folderRequest=request==PICK_FOLDER_COPY||request==PICK_FOLDER_MOVE;
        String folderSource=folderRequest?pendingFolderSource:null;
        if(folderRequest)pendingFolderSource=null;
        if(result!=RESULT_OK || data==null)return; Uri uri=data.getData();
        if(folderRequest){persistGrant(uri,data.getFlags());prepareFolderTransfer(folderSource,uri,request==PICK_FOLDER_MOVE);return;}
        if(request==PICK_MEDIA) {
            ArrayList<String> queue=new ArrayList<>(); if(data.getClipData()!=null)for(int i=0;i<data.getClipData().getItemCount();i++)queue.add(data.getClipData().getItemAt(i).getUri().toString());else if(uri!=null)queue.add(uri.toString());
            for(String value:queue)persistGrant(Uri.parse(value),data.getFlags());
            if(!queue.isEmpty())submit(() -> { MediaItem first=repository.describe(Uri.parse(queue.get(0)));runOnUiThread(() -> {if(!destroyed)launch(first.uri,first.name,"Auto",queue);}); });return;
        }
        if(uri==null)return;
        if(request==PICK_ROOT) {
            synchronized(DirectoryRenameJournal.LOCK) {
                if(new DirectoryMutationGuard(this).blocksPathPreference("document_trees")){Ui.message(this,"Finish folder recovery before changing folders");return;}
                persistGrant(uri,data.getFlags());Set<String> roots=new HashSet<>(preferences.getStringSet("document_trees",Collections.<String>emptySet()));roots.add(uri.toString());preferences.edit().putStringSet("document_trees",roots).apply();
            }
            refresh();
        }else {persistGrant(uri,data.getFlags());if(sources!=null)prepareTransfer(sources,uri,request==PICK_MOVE);}
    }
    private void persistGrant(Uri uri,int flags) { try { getContentResolver().takePersistableUriPermission(uri,flags&(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION)); }catch(SecurityException ignored) { } }
    @Override public void onBackPressed() {
        if(dismissMenu(false))return;
        if(selectionMode){clearSelection();render();}
        else if(searchExpanded){closeSearch();}
        else if(!query.isEmpty()){query="";render();}
        else if(folder!=null){
            String parentRow = "f:" + folder;
            folder=folderTrail.isEmpty()?null:folderTrail.remove(folderTrail.size()-1);
            render(parentRow);
        }
        else super.onBackPressed();
    }
    @Override public void onDestroy() { dismissMenu(false);cancelProperties();propertiesExecutor.shutdownNow();if(sortMetadata!=null)sortMetadata.cancel();activityStopped=true;destroyed=true;folderDeleteGeneration++;if(folderDeletion!=null)folderDeletion.cancel();if(folderDeleteDialog!=null)folderDeleteDialog.dismiss();if(!isChangingConfigurations()&&fileTransfer!=null)fileTransfer.cancel();if(fileTransferDialog!=null)fileTransferDialog.dismiss();if(scan!=null)scan.cancel();if(scanTask!=null)scanTask.cancel(true);for(Cancellation token:thumbnailRequests)token.cancel();thumbnailRequests.clear();workers.shutdownNow();super.onDestroy(); }
    private static String message(Exception error) { return error.getMessage()==null?error.getClass().getSimpleName():error.getMessage(); }
    private static void updateRowSelection(View view,String name,boolean selected) {
        view.setSelected(selected);
        String state=selected?"Selected":"Not selected";
        view.setContentDescription(state+", "+name);
        if(Build.VERSION.SDK_INT>=30)Api30.setStateDescription(view,state);
    }
    private static final class Api30 {
        static void setStateDescription(View view,String state) { view.setStateDescription(state); }
    }
    private final class Holder {
        String key;
        final boolean grid; final LinearLayout view,details; final FrameLayout imageFrame; final ImageView image; final IconView folderIcon,more; final TextView name,info,tag,duration,last; Cancellation request;
        Holder(boolean gridMode) {
            boolean tv = Ui.isTelevision(MainActivity.this);
            grid=gridMode;view=new LinearLayout(MainActivity.this);view.setGravity(Gravity.CENTER_VERTICAL);view.setOrientation(grid?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
            view.setBackground(Ui.rowFocusDrawable(MainActivity.this,6,Ui.bgColor(MainActivity.this),Ui.selectedRowColor(MainActivity.this)));
            view.setPadding(Ui.dp(MainActivity.this,12),Ui.dp(MainActivity.this,8),Ui.dp(MainActivity.this,8),Ui.dp(MainActivity.this,8));
            if (grid && tv) {
                view.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
                view.setFocusable(false);
            } else {
                view.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
                view.setFocusable(true);
            }
            imageFrame=new FrameLayout(MainActivity.this);view.addView(imageFrame,new LinearLayout.LayoutParams(grid?-1:Ui.dp(MainActivity.this,96),Ui.dp(MainActivity.this,grid?110:56)));
            image=new ImageView(MainActivity.this);image.setScaleType(ImageView.ScaleType.CENTER_CROP);image.setBackgroundColor(Ui.thumbBgColor(MainActivity.this));imageFrame.addView(image,new FrameLayout.LayoutParams(-1,-1));
            folderIcon=new IconView(MainActivity.this,"Folder",Ui.folderColor(MainActivity.this));folderIcon.setFocusable(false);imageFrame.addView(folderIcon,new FrameLayout.LayoutParams(-1,-1));
            tag=Ui.text(MainActivity.this,"NEW",tv?12:10,Color.WHITE);tag.setBackgroundColor(0xff409f5b);imageFrame.addView(tag,new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.END));
            duration=Ui.text(MainActivity.this,"",tv?13:11,Color.WHITE);duration.setBackgroundColor(0xaa000000);imageFrame.addView(duration,new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.END));
            details=new LinearLayout(MainActivity.this);details.setOrientation(LinearLayout.VERTICAL);details.setPadding(Ui.dp(MainActivity.this,12),0,0,0);
            name=Ui.text(MainActivity.this,"",16,Ui.textPrimary(MainActivity.this));name.setMaxLines(2);details.addView(name);
            last=Ui.text(MainActivity.this,"",tv?13:11,Ui.accentTextColor(MainActivity.this));details.addView(last);
            info=Ui.text(MainActivity.this,"",tv?14:12,Ui.textSecondary(MainActivity.this));info.setPadding(0,Ui.dp(MainActivity.this,5),0,0);details.addView(info);
            view.addView(details,new LinearLayout.LayoutParams(grid?-1:0,-2,grid?0:1));more=new IconView(MainActivity.this,"More",Ui.rowIconColor(MainActivity.this));more.setFocusable(!(grid && tv));view.addView(more,new LinearLayout.LayoutParams(Ui.dp(MainActivity.this,48),Ui.dp(MainActivity.this,48)));view.setTag(this);
            if (!grid) {
                view.setOnKeyListener((v, keyCode, event) -> {
                    if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                            && keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                            && more.getVisibility() == View.VISIBLE) {
                        more.requestFocus();
                        return true;
                    }
                    return false;
                });
                more.setOnKeyListener((v, keyCode, event) -> {
                    if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                            && keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
                        view.requestFocus();
                        return true;
                    }
                    return false;
                });
            }
        }
    }
    private final class RowAdapter extends BaseAdapter {
        @Override public boolean hasStableIds(){return true;}
        public int getCount(){return rows.size();}public Object getItem(int position){return rows.get(position);}
        public long getItemId(int position){Row r=rows.get(position);return ((long)rowKey(r).hashCode()) & 0xffffffffL;}
        public View getView(int position,View reusable,ViewGroup parent) {
            Row row=rows.get(position);Holder holder=reusable!=null && reusable.getTag() instanceof Holder?(Holder)reusable.getTag():null;
            if(holder!=null && holder.request!=null){holder.request.cancel();thumbnailRequests.remove(holder.request);holder.request=null;}
            boolean gridMode = renderGrid;
            if(holder==null || holder.grid!=gridMode)holder=new Holder(gridMode);
            holder.key = rowKey(row);
            boolean tv = appliedTvMode;
            if (!(holder.grid && tv)) {
                holder.view.setOnClickListener(v -> activateRow(row));holder.view.setOnLongClickListener(v -> longClickRow(row));
            }
            boolean rowSelected=isSelected(row);updateRowSelection(holder.view,row.title,rowSelected);holder.name.setText(row.title);holder.info.setText(row.info);
            holder.image.setTag(row.item==null?null:row.item.uri);holder.folderIcon.setVisibility(row.item==null?View.VISIBLE:View.GONE);
            holder.more.setContentDescription("More options for "+row.title);
            boolean showMore = !selectionMode && !(holder.grid && tv) && (row.item != null || tv);
            holder.more.setVisibility(showMore ? View.VISIBLE : View.GONE);
            if (showMore) holder.more.setOnClickListener(v -> rowMenu(row));
            holder.duration.setVisibility(View.GONE);holder.tag.setVisibility(View.GONE);holder.last.setVisibility(View.GONE);
            if(row.item!=null) {
                PlaybackStateStore.MarkerState state=markerState(row.item.uri);
                holder.name.setTextColor(state.watched?renderTextSecondary:renderTextPrimary);
                if(state.lastWatchMs>0 && state.lastWatchMs==lastPlayedThreshold){holder.last.setText("Last played");holder.last.setVisibility(View.VISIBLE);}
                if(LibraryMarkers.isNew(state.watched,state.lastWatchMs,state.finishedMs,
                    state.fileTimeOverrideMs,row.item.modifiedMs,renderNewBadgeDays,renderNowMs))holder.tag.setVisibility(View.VISIBLE);
                if(row.item.durationMs>0){holder.duration.setText(Ui.time(row.item.durationMs));holder.duration.setVisibility(View.VISIBLE);}
                int thumbW = Ui.dp(MainActivity.this, holder.grid ? 180 : 96);
                int thumbH = Ui.dp(MainActivity.this, holder.grid ? 110 : 56);
                Bitmap cachedThumb = thumbnails.getCached(row.item, thumbW, thumbH);
                boolean needsMetadata = row.item.durationMs == 0 || row.item.width == 0 || row.item.height == 0;
                if (cachedThumb != null) {
                    holder.image.setImageBitmap(cachedThumb);
                } else {
                    holder.image.setImageBitmap(null);
                }
                if (cachedThumb == null || needsMetadata) {
                    final Holder target = holder;
                    final Cancellation token = holder.request = new Cancellation();
                    thumbnailRequests.add(token);
                    if (cachedThumb == null) {
                        thumbnails.request(row.item, thumbW, thumbH, token,
                            image -> { if (!destroyed && row.item.uri.equals(target.image.getTag())) target.image.setImageBitmap(image); });
                    }
                    if (needsMetadata) {
                        final Set<String> fields = renderFields;
                        final boolean watched = state.watched;
                        final DateFormat dateFormat = fields.contains("date") ? DateFormat.getDateInstance() : null;
                        metadata.request(row.item, token, value -> {
                            if (destroyed || directoryBusy || token.isCancelled() || target.request != token || !row.item.uri.equals(target.image.getTag())) return;
                            target.info.setText(mediaInfo(value, fields, watched, dateFormat));
                            if (value.durationMs > 0) { target.duration.setText(Ui.time(value.durationMs)); target.duration.setVisibility(View.VISIBLE); }
                        });
                    }
                }
            } else {
                holder.image.setImageBitmap(null);
                holder.name.setTextColor(renderTextPrimary);
            }
            return holder.view;
        }
    }
}
