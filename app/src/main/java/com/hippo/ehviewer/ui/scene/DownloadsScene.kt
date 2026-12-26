/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.ui.scene

import android.annotation.SuppressLint
import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.util.size
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.hippo.app.CheckBoxDialogBuilder
import com.hippo.app.EditTextDialogBuilder
import com.hippo.easyrecyclerview.EasyRecyclerView
import com.hippo.easyrecyclerview.EasyRecyclerView.CustomChoiceListener
import com.hippo.easyrecyclerview.FastScroller
import com.hippo.easyrecyclerview.FastScroller.OnDragHandlerListener
import com.hippo.easyrecyclerview.HandlerDrawable
import com.hippo.easyrecyclerview.LinearDividerItemDecoration
import com.hippo.easyrecyclerview.MarginItemDecoration
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.getThumbKey
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadManager.DownloadInfoListener
import com.hippo.ehviewer.download.DownloadService
import com.hippo.ehviewer.download.DownloadService.Companion.clear
import com.hippo.ehviewer.spider.DownloadInfoMagics.encodeMagicRequest
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.ui.GalleryActivity
import com.hippo.ehviewer.widget.SimpleRatingView
import com.hippo.scene.Announcer
import com.hippo.unifile.UniFile
import com.hippo.util.getParcelableCompat
import com.hippo.util.launchIO
import com.hippo.util.launchNonCancellable
import com.hippo.util.launchUI
import com.hippo.view.ViewTransition
import com.hippo.widget.FabLayout
import com.hippo.widget.FabLayout.OnClickFabListener
import com.hippo.widget.LoadImageView
import com.hippo.widget.recyclerview.AutoStaggeredGridLayoutManager
import com.hippo.yorozuya.FileUtils
import com.hippo.yorozuya.LayoutUtils
import com.hippo.yorozuya.ObjectUtils
import com.hippo.yorozuya.ViewUtils
import com.hippo.yorozuya.collect.LongList
import java.util.LinkedList
import rikka.core.res.resolveColor

@SuppressLint("RtlHardcoded")
class DownloadsScene :
    ToolbarScene(),
    DownloadInfoListener,
    OnClickFabListener,
    OnDragHandlerListener {
    private lateinit var mLabels: MutableList<String>
    private var mLabel: String? = null
    private var mList: MutableList<DownloadInfo>? = null
    private var mTip: TextView? = null
    private var mFastScroller: FastScroller? = null
    private var mRecyclerView: EasyRecyclerView? = null
    private var mViewTransition: ViewTransition? = null
    private var mFabLayout: FabLayout? = null
    private var mAdapter: DownloadAdapter? = null
    private var mItemTouchHelper: ItemTouchHelper? = null
    private var mLayoutManager: AutoStaggeredGridLayoutManager? = null
    private var mLabelAdapter: DownloadLabelAdapter? = null
    private var mLabelItemTouchHelper: ItemTouchHelper? = null
    private var mKeyword: String? = null
    private var mFilterUploader: String? = null
    private var mFilterMinRating: Float? = null
    private var mFilterMinOpens: Int? = null
    private var mSort = Settings.defaultSortingMethod
    private var authorSort = Settings.authorViewSort
    private var gridMode = Settings.downloadGridMode
    private var starredOnly = false
    private var followedUploadersOnly = false
    private var mListDecoration: MarginItemDecoration? = null
    private var mGridDecoration: MarginItemDecoration? = null
    private var tagMatches: Set<Long>? = null
    private var tagFilterJob: kotlinx.coroutines.Job? = null
    private var authorSyncJob: kotlinx.coroutines.Job? = null
    private var authorViewMode = Settings.authorViewMode
    private var selectedAuthor: String? = Settings.authorViewSelected
    private var selectedAuthorTitle: String? = Settings.authorViewSelectedTitle
    private var parodyViewMode = Settings.parodyViewMode
    private var characterViewMode = Settings.characterViewMode
    private var selectedParody: String? = Settings.parodyViewSelected
    private var selectedParodyTitle: String? = Settings.parodyViewSelectedTitle
    private var selectedCharacter: String? = Settings.characterViewSelected
    private var selectedCharacterTitle: String? = Settings.characterViewSelectedTitle
    private var uploaderViewMode = Settings.uploaderViewMode
    private var selectedUploader: String? = Settings.uploaderViewSelected
    private var selectedUploaderTitle: String? = Settings.uploaderViewSelectedTitle
    private var savedAuthorScrollState: Parcelable? = null
    private var savedSubScrollState: Parcelable? = null
    private var authorFolders: List<com.hippo.ehviewer.tags.AuthorIndex.AuthorFolder> = emptyList()
    private var mType = -1
    private var mInitPosition = -1
    private val pickArchiveLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) showImportTitleDialog(uri, isFolder = false)
    }
    private val pickFolderLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) showImportTitleDialog(uri, isFolder = true)
    }

    override fun getNavCheckedItem(): Int = R.id.nav_downloads

    private fun initLabels() {
        val listLabel = DownloadManager.labelList
        mLabels = ArrayList(listLabel.size + LABEL_OFFSET)
        // Add "All" and "Default" label names
        mLabels.add(getString(R.string.download_all))
        mLabels.add(getString(R.string.default_download_label_name))
        listLabel.forEach {
            mLabels.add(it.label!!)
        }
    }

    private fun handleArguments(args: Bundle?): Boolean {
        if (null == args) {
            return false
        }
        if (ACTION_CLEAR_DOWNLOAD_SERVICE == args.getString(KEY_ACTION)) {
            clear()
        }
        val gid = args.getLong(KEY_GID, -1L)
        if (-1L != gid) {
            DownloadManager.getDownloadInfo(gid)?.let {
                mLabel = it.label
                authorViewMode = false
                parodyViewMode = false
                characterViewMode = false
                uploaderViewMode = false
                selectedAuthor = null
                selectedAuthorTitle = null
                selectedParody = null
                selectedParodyTitle = null
                selectedCharacter = null
                selectedCharacterTitle = null
                selectedUploader = null
                selectedUploaderTitle = null
                starredOnly = false
                followedUploadersOnly = false
                tagMatches = null
                mType = -1
                updateForLabel()
                updateView()

                // Get position
                if (null != mList) {
                    val position = mList!!.indexOf(it)
                    if (position >= 0 && null != mRecyclerView) {
                        mRecyclerView!!.scrollToPosition(position)
                    } else {
                        mInitPosition = position
                    }
                }
                return true
            }
        }
        return false
    }

    override fun onNewArguments(args: Bundle) {
        handleArguments(args)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DownloadManager.addDownloadInfoListener(this)
        if (savedInstanceState == null) {
            onInit()
        } else {
            onRestore(savedInstanceState)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mList = null
        DownloadManager.removeDownloadInfoListener(this)
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun updateForLabel() {
        var list: MutableList<DownloadInfo>?
        if (mLabel == null) {
            list = DownloadManager.allDownloadInfoList
        } else if (mLabel == getString(R.string.default_download_label_name)) {
            list = DownloadManager.defaultDownloadInfoList
        } else {
            list = DownloadManager.getLabelDownloadInfoList(mLabel)
            if (list == null) {
                mLabel = null
                list = DownloadManager.allDownloadInfoList
            }
        }

        mList = when (mType) {
            in 0..4 -> list.filter { it.state == mType }.toMutableList()
            5 -> {
                val kw = mKeyword
                if (kw.isNullOrBlank()) list else list.filter { EhUtils.getSuitableTitle(it).contains(kw, true) }.toMutableList()
            }
            6 -> {
                val up = mFilterUploader
                if (up.isNullOrBlank()) list else list.filter { it.uploader?.contains(up, true) == true }.toMutableList()
            }
            7 -> {
                val minR = mFilterMinRating
                if (minR == null) list else list.filter { it.rating >= minR }.toMutableList()
            }
            8 -> {
                val minO = mFilterMinOpens
                if (minO == null) list else list.filter { com.hippo.ehviewer.tags.AuthorIndex.openCount(it.gid) >= minO }.toMutableList()
            }
            else -> list
        }

        tagMatches?.let { ids -> mList = mList!!.filter { it.gid in ids }.toMutableList() }
        if (authorViewMode && selectedAuthor != null) {
            mList = mList!!.filter { com.hippo.ehviewer.tags.AuthorIndex.authorKey(it) == selectedAuthor }.toMutableList()
        }
        if (parodyViewMode && selectedParody != null) {
            val sel = selectedParody!!
            mList = mList!!.filter { matchesTagKey(com.hippo.ehviewer.tags.AuthorIndex.parodyKeys(it.gid), sel) }.toMutableList()
        }
        if (characterViewMode && selectedCharacter != null) {
            val sel = selectedCharacter!!
            mList = mList!!.filter { matchesTagKey(com.hippo.ehviewer.tags.AuthorIndex.characterKeys(it.gid), sel) }.toMutableList()
        }
        if (uploaderViewMode && selectedUploader != null) {
            val sel = selectedUploader!!
            mList = mList!!.filter { (it.uploader?.trim()?.lowercase().orEmpty()) == sel }.toMutableList()
        }
        if (starredOnly) {
            mList = mList!!.filter { com.hippo.ehviewer.tags.AuthorIndex.isStarred(it.gid) }.toMutableList()
        }
        if (followedUploadersOnly) {
            val followed = Settings.enabledFollowedUploaders().map { it.lowercase() }.toSet()
            mList = mList!!.filter { it.uploader?.trim()?.lowercase() in followed }.toMutableList()
        }
        if (mSort == 10) {
            mList = ArrayList(mList!!.shuffled())
        } else if (mSort == 16) {
            mList = com.hippo.ehviewer.tags.AuthorIndex.clusterBySimilarity(mList!!).toMutableList()
        } else {
            mList!!.sortWith { o1, o2 ->
                val title1 = EhUtils.getSuitableTitle(o1)
                val title2 = EhUtils.getSuitableTitle(o2)
                when (mSort) {
                    0 -> o2.time.compareTo(o1.time)
                    1 -> o1.time.compareTo(o2.time)
                    2 -> title1.compareTo(title2, true)
                    3 -> title2.compareTo(title1, true)
                    4 -> compareAuthor(o1, o2, title1, title2, descending = false)
                    5 -> compareAuthor(o1, o2, title1, title2, descending = true)
                    6 -> getName(title1).compareTo(getName(title2), true)
                    7 -> getName(title2).compareTo(getName(title1), true)
                    8 -> o1.category.compareTo(o2.category)
                    9 -> o2.category.compareTo(o1.category)
                    11 -> compareOpenCount(o1, o2, title1, title2, descending = true)
                    12 -> compareOpenCount(o1, o2, title1, title2, descending = false)
                    13 -> o2.rating.compareTo(o1.rating).let { if (it != 0) it else title1.compareTo(title2, true) }
                    14 -> o1.rating.compareTo(o2.rating).let { if (it != 0) it else title1.compareTo(title2, true) }
                    15 -> (o2.posted ?: "").compareTo(o1.posted ?: "").let { if (it != 0) it else o2.time.compareTo(o1.time) }
                    else -> 0
                }
            }
        }
        authorFolders = when {
            authorViewMode && selectedAuthor == null -> com.hippo.ehviewer.tags.AuthorIndex.groupFolders(
                mList!!,
                getString(R.string.download_author_unknown),
                sortMode = authorSort,
            )
            parodyViewMode && selectedParody == null -> com.hippo.ehviewer.tags.AuthorIndex.groupTagFolders(
                mList!!,
                namespace = "parody",
                unknownLabel = getString(R.string.download_parody_unknown),
                sortMode = authorSort,
            )
            characterViewMode && selectedCharacter == null -> com.hippo.ehviewer.tags.AuthorIndex.groupTagFolders(
                mList!!,
                namespace = "character",
                unknownLabel = getString(R.string.download_character_unknown),
                sortMode = authorSort,
            )
            uploaderViewMode && selectedUploader == null -> com.hippo.ehviewer.tags.AuthorIndex.groupUploaderFolders(
                mList!!,
                unknownLabel = getString(R.string.download_uploader_unknown),
                sortMode = authorSort,
            )
            else -> emptyList()
        }

        mAdapter?.notifyDataSetChanged()

        updateTitle()
        Settings.putRecentDownloadLabel(mLabel)
        Settings.putAuthorViewMode(authorViewMode)
        Settings.putAuthorViewSelected(selectedAuthor)
        Settings.putAuthorViewSelectedTitle(selectedAuthorTitle)
        Settings.parodyViewMode = parodyViewMode
        Settings.characterViewMode = characterViewMode
        Settings.parodyViewSelected = selectedParody
        Settings.parodyViewSelectedTitle = selectedParodyTitle
        Settings.characterViewSelected = selectedCharacter
        Settings.characterViewSelectedTitle = selectedCharacterTitle
        Settings.uploaderViewMode = uploaderViewMode
        Settings.uploaderViewSelected = selectedUploader
        Settings.uploaderViewSelectedTitle = selectedUploaderTitle
    }

    private fun isFolderLevel(): Boolean = when {
        authorViewMode && selectedAuthor == null -> true
        parodyViewMode && selectedParody == null -> true
        characterViewMode && selectedCharacter == null -> true
        uploaderViewMode && selectedUploader == null -> true
        else -> false
    }

    private fun matchesTagKey(keys: List<String>, selectedKey: String): Boolean = if (selectedKey.isEmpty()) {
        keys.isEmpty()
    } else {
        keys.any { it.equals(selectedKey, ignoreCase = true) }
    }

    private fun openAuthorFolder(folder: com.hippo.ehviewer.tags.AuthorIndex.AuthorFolder) {
        when {
            authorViewMode && selectedAuthor == null -> {
                savedAuthorScrollState = mLayoutManager?.onSaveInstanceState()
                selectedAuthor = folder.authorKey
                selectedAuthorTitle = folder.displayName
            }
            parodyViewMode && selectedParody == null -> {
                savedAuthorScrollState = mLayoutManager?.onSaveInstanceState()
                selectedParody = folder.authorKey
                selectedParodyTitle = folder.displayName
            }
            characterViewMode && selectedCharacter == null -> {
                savedSubScrollState = mLayoutManager?.onSaveInstanceState()
                selectedCharacter = folder.authorKey
                selectedCharacterTitle = folder.displayName
            }
            uploaderViewMode && selectedUploader == null -> {
                savedAuthorScrollState = mLayoutManager?.onSaveInstanceState()
                selectedUploader = folder.authorKey
                selectedUploaderTitle = folder.displayName
            }
        }
        updateForLabel()
        updateView()
        mLayoutManager?.scrollToPositionWithOffset(0, 0)
    }

    private fun updateTitle() {
        val labelTitle = mLabel ?: getString(R.string.download_all)
        setTitle(
            when {
                authorViewMode && selectedAuthor != null -> "${selectedAuthorTitle ?: getString(R.string.download_author_unknown)} ($labelTitle)"
                authorViewMode -> "${getString(R.string.download_author_view)} ($labelTitle)"
                parodyViewMode && selectedParody != null && characterViewMode && selectedCharacter != null ->
                    "${selectedParodyTitle ?: getString(R.string.download_parody_unknown)} / ${selectedCharacterTitle ?: getString(R.string.download_character_unknown)} ($labelTitle)"
                parodyViewMode && selectedParody != null ->
                    "${selectedParodyTitle ?: getString(R.string.download_parody_unknown)} ($labelTitle)"
                parodyViewMode -> "${getString(R.string.download_parody_view)} ($labelTitle)"
                characterViewMode && selectedCharacter != null ->
                    "${selectedCharacterTitle ?: getString(R.string.download_character_unknown)} ($labelTitle)"
                characterViewMode -> "${getString(R.string.download_character_view)} ($labelTitle)"
                uploaderViewMode && selectedUploader != null ->
                    "${selectedUploaderTitle ?: getString(R.string.download_uploader_unknown)} ($labelTitle)"
                uploaderViewMode -> "${getString(R.string.download_uploader_view)} ($labelTitle)"
                else -> getString(R.string.scene_download_title, labelTitle)
            },
        )
        setMenuItemVisible(R.id.action_author_sort, isFolderLevel())
    }

    private fun onInit() {
        if (!handleArguments(arguments)) {
            mLabel = Settings.recentDownloadLabel
            updateForLabel()
        }
    }

    private fun onRestore(savedInstanceState: Bundle) {
        mLabel = savedInstanceState.getString(KEY_LABEL)
        authorViewMode = savedInstanceState.getBoolean(KEY_AUTHOR_VIEW, authorViewMode)
        selectedAuthor = savedInstanceState.getString(KEY_SELECTED_AUTHOR)
        selectedAuthorTitle = savedInstanceState.getString(KEY_SELECTED_AUTHOR_TITLE)
        parodyViewMode = savedInstanceState.getBoolean(KEY_PARODY_VIEW, parodyViewMode)
        selectedParody = savedInstanceState.getString(KEY_SELECTED_PARODY)
        selectedParodyTitle = savedInstanceState.getString(KEY_SELECTED_PARODY_TITLE)
        characterViewMode = savedInstanceState.getBoolean(KEY_CHARACTER_VIEW, characterViewMode)
        selectedCharacter = savedInstanceState.getString(KEY_SELECTED_CHARACTER)
        selectedCharacterTitle = savedInstanceState.getString(KEY_SELECTED_CHARACTER_TITLE)
        uploaderViewMode = savedInstanceState.getBoolean(KEY_UPLOADER_VIEW, uploaderViewMode)
        selectedUploader = savedInstanceState.getString(KEY_SELECTED_UPLOADER)
        selectedUploaderTitle = savedInstanceState.getString(KEY_SELECTED_UPLOADER_TITLE)
        starredOnly = savedInstanceState.getBoolean(KEY_STARRED_ONLY, false)
        followedUploadersOnly = savedInstanceState.getBoolean(KEY_FOLLOWED_ONLY, false)
        mType = savedInstanceState.getInt(KEY_TYPE_FILTER, -1)
        savedAuthorScrollState = savedInstanceState.getParcelableCompat(KEY_AUTHOR_SCROLL_STATE)
        savedSubScrollState = savedInstanceState.getParcelableCompat(KEY_SUB_SCROLL_STATE)
        updateForLabel()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LABEL, mLabel)
        outState.putBoolean(KEY_AUTHOR_VIEW, authorViewMode)
        outState.putString(KEY_SELECTED_AUTHOR, selectedAuthor)
        outState.putString(KEY_SELECTED_AUTHOR_TITLE, selectedAuthorTitle)
        outState.putBoolean(KEY_PARODY_VIEW, parodyViewMode)
        outState.putString(KEY_SELECTED_PARODY, selectedParody)
        outState.putString(KEY_SELECTED_PARODY_TITLE, selectedParodyTitle)
        outState.putBoolean(KEY_CHARACTER_VIEW, characterViewMode)
        outState.putString(KEY_SELECTED_CHARACTER, selectedCharacter)
        outState.putString(KEY_SELECTED_CHARACTER_TITLE, selectedCharacterTitle)
        outState.putBoolean(KEY_UPLOADER_VIEW, uploaderViewMode)
        outState.putString(KEY_SELECTED_UPLOADER, selectedUploader)
        outState.putString(KEY_SELECTED_UPLOADER_TITLE, selectedUploaderTitle)
        outState.putBoolean(KEY_STARRED_ONLY, starredOnly)
        outState.putBoolean(KEY_FOLLOWED_ONLY, followedUploadersOnly)
        outState.putInt(KEY_TYPE_FILTER, mType)
        outState.putParcelable(KEY_AUTHOR_SCROLL_STATE, savedAuthorScrollState)
        outState.putParcelable(KEY_SUB_SCROLL_STATE, savedSubScrollState)
    }

    override fun onCreateViewWithToolbar(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.scene_download, container, false)
        val content = ViewUtils.`$$`(view, R.id.content)
        mRecyclerView = ViewUtils.`$$`(content, R.id.recycler_view) as EasyRecyclerView
        mFastScroller = ViewUtils.`$$`(content, R.id.fast_scroller) as FastScroller
        mFabLayout = ViewUtils.`$$`(view, R.id.fab_layout) as FabLayout
        mTip = ViewUtils.`$$`(view, R.id.tip) as TextView
        mViewTransition = ViewTransition(content, mTip)
        val context = context
        val resources = context!!.resources
        val drawable = ContextCompat.getDrawable(requireContext(), R.drawable.big_download)
        drawable!!.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
        mTip!!.setCompoundDrawables(null, drawable, null, null)
        mAdapter = DownloadAdapter()
        mAdapter!!.setHasStableIds(true)
        mRecyclerView!!.adapter = mAdapter
        mLayoutManager = AutoStaggeredGridLayoutManager(0, StaggeredGridLayoutManager.VERTICAL)
        mRecyclerView!!.layoutManager = mLayoutManager
        mRecyclerView!!.clipToPadding = false
        mRecyclerView!!.clipChildren = false
        mRecyclerView!!.setChoiceMode(EasyRecyclerView.CHOICE_MODE_MULTIPLE_CUSTOM)
        mRecyclerView!!.setCustomCheckedListener(DownloadChoiceListener())
        // Cancel change animation
        val itemAnimator = mRecyclerView!!.itemAnimator
        if (itemAnimator is SimpleItemAnimator) {
            itemAnimator.supportsChangeAnimations = false
        }
        applyLayoutMode()
        if (mInitPosition >= 0) {
            mRecyclerView!!.scrollToPosition(mInitPosition)
            mInitPosition = -1
        }
        mItemTouchHelper = ItemTouchHelper(DownloadItemTouchHelperCallback())
        mItemTouchHelper!!.attachToRecyclerView(mRecyclerView)
        mFastScroller!!.attachToRecyclerView(mRecyclerView)
        val handlerDrawable = HandlerDrawable()
        handlerDrawable.setColor(theme.resolveColor(R.attr.widgetColorThemeAccent))
        mFastScroller!!.setHandlerDrawable(handlerDrawable)
        mFastScroller!!.setOnDragHandlerListener(this)
        mFabLayout!!.setExpanded(expanded = false, animation = false)
        mFabLayout!!.setHidePrimaryFab(true)
        mFabLayout!!.setAutoCancel(false)
        mFabLayout!!.setOnClickFabListener(this)
        addAboveSnackView(mFabLayout!!)
        updateView()
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        updateTitle()
        setNavigationIcon(R.drawable.ic_baseline_menu_24)
        setMenuItemChecked(R.id.action_grid_mode, gridMode)
        setMenuItemChecked(R.id.action_starred_only, starredOnly)
        setMenuItemChecked(R.id.action_followed_uploaders_only, followedUploadersOnly)
        setMenuItemChecked(R.id.action_prefer_translated, Settings.preferTranslatedGallery)
        setMenuItemVisible(R.id.action_author_sort, isFolderLevel())
    }

    private fun applyLayoutMode() {
        val recyclerView = mRecyclerView ?: return
        val layoutManager = mLayoutManager ?: return
        val res = resources
        if (gridMode) {
            layoutManager.setColumnSize(Settings.thumbSize)
            layoutManager.setStrategy(AutoStaggeredGridLayoutManager.STRATEGY_SUITABLE_SIZE)
            mListDecoration?.let { recyclerView.removeItemDecoration(it) }
            if (mGridDecoration == null) {
                val interval = res.getDimensionPixelOffset(R.dimen.gallery_grid_interval)
                val paddingH = res.getDimensionPixelOffset(R.dimen.gallery_grid_margin_h)
                val paddingV = res.getDimensionPixelOffset(R.dimen.gallery_grid_margin_v)
                mGridDecoration = MarginItemDecoration(interval, paddingH, paddingV, paddingH, paddingV)
            }
            recyclerView.removeItemDecoration(mGridDecoration!!)
            recyclerView.addItemDecoration(mGridDecoration!!)
        } else {
            layoutManager.setColumnSize(Settings.detailSize)
            layoutManager.setStrategy(AutoStaggeredGridLayoutManager.STRATEGY_MIN_SIZE)
            mGridDecoration?.let { recyclerView.removeItemDecoration(it) }
            if (mListDecoration == null) {
                val interval = res.getDimensionPixelOffset(R.dimen.gallery_list_interval)
                val paddingH = res.getDimensionPixelOffset(R.dimen.gallery_list_margin_h)
                val paddingV = res.getDimensionPixelOffset(R.dimen.gallery_list_margin_v)
                mListDecoration = MarginItemDecoration(interval, paddingH, paddingV, paddingH, paddingV)
            }
            recyclerView.removeItemDecoration(mListDecoration!!)
            recyclerView.addItemDecoration(mListDecoration!!)
        }
    }

    override fun onResume() {
        super.onResume()
        syncAuthorIndex()
    }

    private fun syncAuthorIndex() {
        val ctx = context?.applicationContext ?: return
        authorSyncJob?.cancel()
        authorSyncJob = lifecycleScope.launchUI {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.hippo.ehviewer.tags.AuthorIndex.sync(ctx, DownloadManager.allDownloadInfoList)
            }
            if (isAdded) {
                updateForLabel()
                updateView()
            }
        }
    }

    override fun onDestroyView() {
        tagFilterJob?.cancel()
        authorSyncJob?.cancel()
        super.onDestroyView()
        if (null != mRecyclerView) {
            mRecyclerView!!.stopScroll()
            mRecyclerView = null
        }
        if (null != mFabLayout) {
            removeAboveSnackView(mFabLayout!!)
            mFabLayout = null
        }
        mRecyclerView = null
        mViewTransition = null
        mAdapter = null
        mLayoutManager = null
    }

    override fun onNavigationClick() {
        toggleDrawer(GravityCompat.START)
    }

    override fun getMenuResId(): Int = R.menu.scene_download

    override fun onMenuItemClick(item: MenuItem): Boolean {
        // Skip when in choice mode
        val activity: Activity? = mainActivity
        if (null == activity || null == mRecyclerView || mRecyclerView!!.isInCustomChoice) {
            return false
        }
        when (item.itemId) {
            R.id.action_views -> {
                showViewSelectorDialog()
                return true
            }
            R.id.action_grid_mode -> {
                gridMode = !gridMode
                Settings.downloadGridMode = gridMode
                item.isChecked = gridMode
                applyLayoutMode()
                mAdapter?.notifyDataSetChanged()
                return true
            }
            R.id.action_starred_only -> {
                starredOnly = !starredOnly
                item.isChecked = starredOnly
                updateForLabel()
                updateView()
                return true
            }
            R.id.action_followed_uploaders_only -> {
                followedUploadersOnly = !followedUploadersOnly
                item.isChecked = followedUploadersOnly
                updateForLabel()
                updateView()
                return true
            }
            R.id.action_prefer_translated -> {
                val next = !Settings.preferTranslatedGallery
                Settings.putPreferTranslatedGallery(next)
                item.isChecked = next
                showTip(
                    if (next) R.string.translation_switched_to_translated else R.string.translation_switched_to_original,
                    LENGTH_SHORT,
                )
                return true
            }
            R.id.action_author_sort -> {
                AlertDialog.Builder(requireActivity())
                    .setSingleChoiceItems(
                        R.array.author_view_sort,
                        authorSort,
                    ) { dialog: DialogInterface, which: Int ->
                        authorSort = which
                        Settings.authorViewSort = which
                        dialog.dismiss()
                        updateForLabel()
                        updateView()
                    }
                    .show()
                return true
            }
            R.id.action_tag_filter -> {
                com.hippo.ehviewer.tags.LocalTagFilterDialog(requireContext()) { query, unknown ->
                    tagFilterJob?.cancel()
                    if (query == null && !unknown) {
                        tagMatches = null
                        updateForLabel()
                        updateView()
                    } else {
                        tagFilterJob = lifecycleScope.launchUI {
                            val dao = com.hippo.ehviewer.tags.GalleryTagDatabase.get(requireContext()).tags()
                            tagMatches = if (unknown) {
                                val known = dao.known().toSet()
                                DownloadManager.allDownloadInfoList.map { it.gid }.filter { it !in known }.toSet()
                            } else {
                                val parsed = com.hippo.ehviewer.tags.TagQuery.parse(query!!)
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { dao.filter(parsed) }
                            }
                            updateForLabel()
                            updateView()
                        }
                    }
                }.show()
                return true
            }
            R.id.action_filter -> {
                AlertDialog.Builder(requireActivity())
                    .setSingleChoiceItems(
                        R.array.download_state,
                        mType + 1,
                    ) { dialog: DialogInterface, which: Int ->
                        dialog.dismiss()
                        when (which) {
                            6 -> showFilterTitleDialog()
                            7 -> showFilterUploaderDialog()
                            8 -> showFilterMinRatingDialog()
                            9 -> showFilterMinOpensDialog()
                            else -> {
                                mType = which - 1
                                mKeyword = null
                                mFilterUploader = null
                                mFilterMinRating = null
                                mFilterMinOpens = null
                                updateForLabel()
                                updateView()
                            }
                        }
                    }
                    .show()
                return true
            }
            R.id.action_start_all -> {
                val intent = Intent(activity, DownloadService::class.java)
                intent.action = DownloadService.ACTION_START_ALL
                ContextCompat.startForegroundService(activity, intent)
                return true
            }
            R.id.action_stop_all -> {
                // DownloadManager Actions
                DownloadManager.stopAllDownload()
                return true
            }
            R.id.action_open_download_labels -> {
                openDrawer(GravityCompat.END)
                return true
            }
            R.id.action_import_archive -> {
                try {
                    pickArchiveLauncher.launch(arrayOf("application/zip", "application/x-cbz", "application/x-rar-compressed", "application/x-7z-compressed", "application/octet-stream", "*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    showTip(R.string.error_cant_find_activity, LENGTH_SHORT)
                }
                return true
            }
            R.id.action_import_folder -> {
                try {
                    pickFolderLauncher.launch(null)
                } catch (_: android.content.ActivityNotFoundException) {
                    showTip(R.string.error_cant_find_activity, LENGTH_SHORT)
                }
                return true
            }
            R.id.action_reset_reading_progress -> {
                AlertDialog.Builder(requireContext())
                    .setMessage(R.string.reset_reading_progress_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _: DialogInterface?, _: Int ->
                        lifecycleScope.launchNonCancellable {
                            // DownloadManager Actions
                            DownloadManager.resetAllReadingProgress()
                        }
                    }.show()
                return true
            }
            R.id.action_start_all_reversed -> {
                val list = mList ?: return true
                val gidList = LongList()
                for (i in list.size - 1 downTo 0) {
                    val info = list[i]
                    if (info.state != DownloadInfo.STATE_FINISH) {
                        gidList.add(info.gid)
                    }
                }
                val intent = Intent(activity, DownloadService::class.java)
                intent.action = DownloadService.ACTION_START_RANGE
                intent.putExtra(DownloadService.KEY_GID_LIST, gidList)
                ContextCompat.startForegroundService(activity, intent)
                return true
            }
            R.id.action_sort -> {
                AlertDialog.Builder(requireActivity())
                    .setSingleChoiceItems(
                        R.array.download_sort,
                        mSort,
                    ) { dialog: DialogInterface, which: Int ->
                        mSort = which
                        Settings.putDefaultSortingMethod(which)
                        dialog.dismiss()
                        updateForLabel()
                        updateView()
                    }
                    .show()
                return true
            }
            else -> return false
        }
    }

    private fun showViewSelectorDialog() {
        val items = arrayOf(
            getString(R.string.download_author_view),
            getString(R.string.download_parody_view),
            getString(R.string.download_character_view),
            getString(R.string.download_uploader_view),
        )
        val checked = booleanArrayOf(authorViewMode, parodyViewMode, characterViewMode, uploaderViewMode)
        val dialog = AlertDialog.Builder(requireActivity())
            .setTitle(R.string.download_views_title)
            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.download_views_reset) { _, _ ->
                applyViewSelection(booleanArrayOf(false, false, false, false))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val count = checked.count { it }
                val valid = count == 0 || count == 1 || (count == 2 && checked[1] && checked[2])
                if (!valid) {
                    showTip(R.string.download_view_invalid_combo, LENGTH_LONG)
                } else {
                    applyViewSelection(checked)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun applyViewSelection(checked: BooleanArray) {
        authorViewMode = checked[0]
        parodyViewMode = checked[1]
        characterViewMode = checked[2]
        uploaderViewMode = checked[3]
        selectedAuthor = null
        selectedAuthorTitle = null
        selectedParody = null
        selectedParodyTitle = null
        selectedCharacter = null
        selectedCharacterTitle = null
        selectedUploader = null
        selectedUploaderTitle = null
        savedAuthorScrollState = null
        savedSubScrollState = null
        updateForLabel()
        updateView()
    }

    private fun showFilterTitleDialog() {
        showTextFilterDialog(getString(R.string.download_filter_title), mKeyword) { text ->
            mType = 5
            mKeyword = text.lowercase()
            updateForLabel()
            updateView()
        }
    }

    private fun showFilterUploaderDialog() {
        showTextFilterDialog(getString(R.string.download_filter_uploader), mFilterUploader) { text ->
            mType = 6
            mFilterUploader = text
            updateForLabel()
            updateView()
        }
    }

    private fun showFilterMinRatingDialog() {
        showTextFilterDialog(getString(R.string.download_filter_min_rating), mFilterMinRating?.toString()) { text ->
            val rating = text.toFloatOrNull() ?: return@showTextFilterDialog
            mType = 7
            mFilterMinRating = rating
            updateForLabel()
            updateView()
        }
    }

    private fun showFilterMinOpensDialog() {
        showTextFilterDialog(getString(R.string.download_filter_min_opens), mFilterMinOpens?.toString()) { text ->
            val opens = text.toIntOrNull() ?: return@showTextFilterDialog
            mType = 8
            mFilterMinOpens = opens
            updateForLabel()
            updateView()
        }
    }

    private fun showTextFilterDialog(hint: String, initial: String?, onConfirm: (String) -> Unit) {
        val builder = EditTextDialogBuilder(requireActivity(), initial, hint)
        builder.setTitle(R.string.search)
        builder.setPositiveButton(android.R.string.ok, null)
        val dialog = builder.show()
        val button: View? = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        button?.setOnClickListener {
            val text = builder.text.trim { it <= ' ' }
            if (TextUtils.isEmpty(text)) {
                builder.setError(getString(R.string.text_is_empty))
            } else {
                builder.setError(null)
                dialog.dismiss()
                onConfirm(text)
            }
        }
    }

    fun updateView() {
        val empty = if (isFolderLevel()) {
            authorFolders.isEmpty()
        } else {
            mList.isNullOrEmpty()
        }
        if (empty) {
            mViewTransition?.showView(1)
        } else {
            mViewTransition?.showView(0)
        }
    }

    override fun onCreateDrawerView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.drawer_list_rv, container, false)
        val toolbar = view.findViewById<Toolbar>(R.id.toolbar)
        toolbar.setTitle(R.string.download_labels)
        toolbar.inflateMenu(R.menu.drawer_download)
        toolbar.setOnMenuItemClickListener { item: MenuItem ->
            val id = item.itemId
            if (id == R.id.action_add) {
                val builder =
                    EditTextDialogBuilder(requireContext(), null, getString(R.string.download_labels))
                builder.setTitle(R.string.new_label_title)
                builder.setPositiveButton(android.R.string.ok, null)
                val dialog = builder.show()
                NewLabelDialogHelper(builder, dialog)
                return@setOnMenuItemClickListener true
            } else if (id == R.id.action_default_download_label) {
                val list = DownloadManager.labelList
                val items = arrayOfNulls<String>(list.size + 2)
                items[0] = getString(R.string.let_me_select)
                items[1] = getString(R.string.default_download_label_name)
                var i = 0
                val n = list.size
                while (i < n) {
                    items[i + 2] = list[i].label
                    i++
                }
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.default_download_label)
                    .setItems(items) { _: DialogInterface?, which: Int ->
                        if (which == 0) {
                            Settings.putHasDefaultDownloadLabel(false)
                        } else {
                            Settings.putHasDefaultDownloadLabel(true)
                            val label: String? = if (which == 1) {
                                null
                            } else {
                                items[which]
                            }
                            Settings.putDefaultDownloadLabel(label)
                        }
                    }.show()
                return@setOnMenuItemClickListener true
            }
            false
        }
        initLabels()
        mLabelAdapter = DownloadLabelAdapter(inflater)
        val recyclerView = view.findViewById<EasyRecyclerView>(R.id.recycler_view_drawer)
        recyclerView.layoutManager = LinearLayoutManager(context)
        val decoration = LinearDividerItemDecoration(
            LinearDividerItemDecoration.VERTICAL,
            theme.resolveColor(R.attr.dividerColor),
            LayoutUtils.dp2pix(context, 1f),
        )
        decoration.setShowLastDivider(true)
        mLabelAdapter!!.setHasStableIds(true)
        mLabelItemTouchHelper = ItemTouchHelper(DownloadLabelItemTouchHelperCallback())
        mLabelItemTouchHelper!!.attachToRecyclerView(recyclerView)
        recyclerView.adapter = mLabelAdapter
        return view
    }

    override fun onBackPressed() {
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice) {
            mRecyclerView!!.outOfCustomChoiceMode()
        } else if (characterViewMode && selectedCharacter != null) {
            selectedCharacter = null
            selectedCharacterTitle = null
            updateForLabel()
            updateView()
            savedSubScrollState?.let { mLayoutManager?.onRestoreInstanceState(it) }
            savedSubScrollState = null
        } else if (parodyViewMode && selectedParody != null) {
            selectedParody = null
            selectedParodyTitle = null
            updateForLabel()
            updateView()
            savedAuthorScrollState?.let { mLayoutManager?.onRestoreInstanceState(it) }
            savedAuthorScrollState = null
        } else if (authorViewMode && selectedAuthor != null) {
            selectedAuthor = null
            selectedAuthorTitle = null
            updateForLabel()
            updateView()
            savedAuthorScrollState?.let { mLayoutManager?.onRestoreInstanceState(it) }
            savedAuthorScrollState = null
        } else if (uploaderViewMode && selectedUploader != null) {
            selectedUploader = null
            selectedUploaderTitle = null
            updateForLabel()
            updateView()
            savedAuthorScrollState?.let { mLayoutManager?.onRestoreInstanceState(it) }
            savedAuthorScrollState = null
        } else {
            super.onBackPressed()
        }
    }

    override fun onStartDragHandler() {
        // Lock right drawer
        setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.END)
    }

    override fun onEndDragHandler() {
        // Restore right drawer
        if (null != mRecyclerView && !mRecyclerView!!.isInCustomChoice) {
            setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.END)
        }
    }

    override fun onClickPrimaryFab(view: FabLayout, fab: FloatingActionButton) {
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice) {
            mRecyclerView!!.outOfCustomChoiceMode()
        }
    }

    override fun onClickSecondaryFab(view: FabLayout, fab: FloatingActionButton, position: Int) {
        val context = context
        val activity = mainActivity
        val recyclerView = mRecyclerView
        if (null == context || null == activity || null == recyclerView) {
            return
        }
        if (0 == position) {
            recyclerView.checkAll()
        } else {
            val list = mList ?: return
            var gidList: LongList? = null
            var downloadInfoList: MutableList<DownloadInfo>? = null
            val collectGid = position == 2 || position == 3 || position == 4 // Start, Stop, Delete
            val collectDownloadInfo = position == 1 || position == 4 || position == 5 || position == 6 || position == 7 // Pin, Delete, Move, Edit Tags, Translate
            if (collectGid) {
                gidList = LongList()
            }
            if (collectDownloadInfo) {
                downloadInfoList = LinkedList()
            }
            if (!isFolderLevel()) {
                recyclerView.checkedItemPositions?.let {
                    for (i in 0 until it.size) {
                        if (it.valueAt(i)) {
                            val pos = it.keyAt(i)
                            if (pos in list.indices) {
                                val info = list[pos]
                                if (collectDownloadInfo) {
                                    downloadInfoList!!.add(info)
                                }
                                if (collectGid) {
                                    gidList!!.add(info.gid)
                                }
                            }
                        }
                    }
                }
            }
            when (position) {
                // Pin to top
                1 -> {
                    val pinList = downloadInfoList!!.reversed()
                    val nowTimeStamp = System.currentTimeMillis()
                    for (i in pinList.indices) {
                        pinList[i].time = nowTimeStamp + i
                        // DB Actions
                        EhDB.putDownloadInfo(pinList[i])
                    }
                    recyclerView.outOfCustomChoiceMode()
                    updateForLabel()
                }
                // Start
                2 -> {
                    val intent = Intent(activity, DownloadService::class.java)
                    intent.action = DownloadService.ACTION_START_RANGE
                    intent.putExtra(DownloadService.KEY_GID_LIST, gidList)
                    ContextCompat.startForegroundService(activity, intent)
                    // Cancel check mode
                    recyclerView.outOfCustomChoiceMode()
                }
                // Stop
                3 -> {
                    // DownloadManager Actions
                    DownloadManager.stopRangeDownload(gidList!!)
                    // Cancel check mode
                    recyclerView.outOfCustomChoiceMode()
                }
                // Delete
                4 -> {
                    val builder = CheckBoxDialogBuilder(
                        context,
                        getString(R.string.download_remove_dialog_message_2, gidList!!.size),
                        getString(R.string.download_remove_dialog_check_text),
                        Settings.removeImageFiles,
                    )
                    val helper = DeleteRangeDialogHelper(
                        downloadInfoList!!,
                        gidList,
                        builder,
                    )
                    builder.setTitle(R.string.download_remove_dialog_title)
                        .setPositiveButton(android.R.string.ok, helper)
                        .show()
                }
                // Move
                5 -> {
                    val labelRawList = DownloadManager.labelList
                    val labelList: MutableList<String> = ArrayList(labelRawList.size + 1)
                    labelList.add(getString(R.string.default_download_label_name))
                    labelRawList.forEach {
                        labelList.add(it.label!!)
                    }
                    val labels = labelList.toTypedArray()
                    val helper = MoveDialogHelper(labels, downloadInfoList!!)
                    AlertDialog.Builder(context)
                        .setTitle(R.string.download_move_dialog_title)
                        .setItems(labels, helper)
                        .show()
                }
                // Edit tags
                6 -> {
                    val target = downloadInfoList?.firstOrNull() ?: return
                    recyclerView.outOfCustomChoiceMode()
                    com.hippo.ehviewer.tags.LocalTagEditDialog(context, target, lifecycleScope) {
                        updateForLabel()
                        updateView()
                    }.show()
                }
                // Translate offline (async queue, multi-select)
                7 -> {
                    val targets = downloadInfoList?.toList().orEmpty()
                    recyclerView.outOfCustomChoiceMode()
                    if (targets.isEmpty()) return
                    if (Settings.translationServerUrl.isBlank()) {
                        showTip(R.string.settings_read_translation_url_empty, LENGTH_SHORT)
                        return
                    }
                    val count = com.hippo.ehviewer.translate.LocalGalleryTranslationQueue.enqueue(
                        context = context,
                        galleries = targets,
                    )
                    if (count > 0) {
                        showTip(getString(R.string.translation_enqueued_batch, count), LENGTH_SHORT)
                    }
                }
            }
        }
    }

    private fun showImportTitleDialog(uri: android.net.Uri, isFolder: Boolean) {
        val ctx = context ?: return
        val suggested = com.hippo.ehviewer.download.LocalGalleryImporter.suggestTitle(ctx, uri, isFolder)
        showTextFilterDialog(getString(R.string.local_import_title), suggested) { title ->
            val targetLabel = mLabel?.takeIf { it != getString(R.string.default_download_label_name) }
            showTip(R.string.local_importing, LENGTH_SHORT)
            val appCtx = ctx.applicationContext
            viewLifecycleOwner.lifecycleScope.launchUI {
                val imported = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val info = if (isFolder) {
                        com.hippo.ehviewer.download.LocalGalleryImporter.importFolder(appCtx, uri, title, targetLabel)
                    } else {
                        com.hippo.ehviewer.download.LocalGalleryImporter.importArchive(appCtx, uri, title, targetLabel)
                    }
                    if (info != null) {
                        com.hippo.ehviewer.tags.AuthorIndex.sync(appCtx, DownloadManager.allDownloadInfoList, forceRebuild = false)
                    }
                    info
                }
                val activeCtx = context ?: return@launchUI
                if (imported == null) {
                    showTip(R.string.local_import_failed, LENGTH_LONG)
                } else {
                    updateForLabel()
                    updateView()
                    com.hippo.ehviewer.tags.LocalTagEditDialog(activeCtx, imported, viewLifecycleOwner.lifecycleScope) {
                        updateForLabel()
                        updateView()
                    }.show()
                }
            }
        }
    }

    override fun onAdd(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
        if (mList !== list) {
            return
        }
        if (isFolderLevel()) {
            updateForLabel()
            updateView()
            return
        }
        mAdapter?.notifyItemInserted(position)
        updateView()
    }

    override fun onUpdate(info: DownloadInfo, list: List<DownloadInfo>) {
        if (null == mList) {
            return
        }
        if (isFolderLevel()) {
            return
        }
        val index = mList!!.indexOf(info)
        if (index >= 0) {
            mAdapter?.notifyItemChanged(index, PAYLOAD_STATE)
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onUpdateAll() {
        mAdapter?.notifyDataSetChanged()
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onReload() {
        mAdapter?.notifyDataSetChanged()
        updateView()
    }

    override fun onChange() {
        lifecycleScope.launchUI {
            mLabel = null
            updateForLabel()
            updateView()
        }
    }

    override fun onRenameLabel(from: String, to: String) {
        if (!ObjectUtils.equal(mLabel, from)) {
            return
        }
        mLabel = to
        updateForLabel()
        updateView()
    }

    override fun onRemove(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
        if (mList !== list) {
            return
        }
        if (isFolderLevel()) {
            updateForLabel()
            updateView()
            return
        }
        mAdapter?.notifyItemRemoved(position)
        updateView()
    }

    override fun onUpdateLabels() {
        // TODO
    }

    private fun bindForState(holder: DownloadHolder, info: DownloadInfo) {
        val context = context ?: return
        when (info.state) {
            DownloadInfo.STATE_NONE -> bindState(
                holder,
                info,
                context.getString(R.string.download_state_none),
            )
            DownloadInfo.STATE_WAIT -> bindState(
                holder,
                info,
                context.getString(R.string.download_state_wait),
            )
            DownloadInfo.STATE_DOWNLOAD -> bindProgress(holder, info)
            DownloadInfo.STATE_FAILED -> {
                val text: String = if (info.legacy <= 0) {
                    context.getString(R.string.download_state_failed)
                } else {
                    context.getString(R.string.download_state_failed_2, info.legacy)
                }
                bindState(holder, info, text)
            }
            DownloadInfo.STATE_FINISH -> bindState(
                holder,
                info,
                context.getString(R.string.download_state_finish),
            )
        }
    }

    private fun bindState(holder: DownloadHolder, info: DownloadInfo, state: String) {
        if (gridMode) return
        holder.uploader?.visibility = View.VISIBLE
        holder.rating.visibility = View.VISIBLE
        holder.category.visibility = View.VISIBLE
        holder.state?.visibility = View.VISIBLE
        holder.progressBar?.visibility = View.GONE
        holder.percent?.visibility = View.GONE
        holder.speed?.visibility = View.GONE
        if (info.state == DownloadInfo.STATE_WAIT || info.state == DownloadInfo.STATE_DOWNLOAD) {
            holder.start?.visibility = View.GONE
            holder.stop?.visibility = View.VISIBLE
        } else {
            holder.start?.visibility = View.VISIBLE
            holder.stop?.visibility = View.GONE
        }
        holder.state?.text = state
        if (mSort == 0 && mType == -1) {
            holder.move?.visibility = View.VISIBLE
        } else {
            holder.move?.visibility = View.GONE
        }
    }

    @SuppressLint("SetTextI18n")
    private fun bindProgress(holder: DownloadHolder, info: DownloadInfo) {
        if (gridMode) return
        holder.uploader?.visibility = View.GONE
        holder.rating.visibility = View.GONE
        holder.category.visibility = View.GONE
        holder.state?.visibility = View.GONE
        holder.progressBar?.visibility = View.VISIBLE
        holder.percent?.visibility = View.VISIBLE
        holder.speed?.visibility = View.VISIBLE
        if (info.state == DownloadInfo.STATE_WAIT || info.state == DownloadInfo.STATE_DOWNLOAD) {
            holder.start?.visibility = View.GONE
            holder.stop?.visibility = View.VISIBLE
        } else {
            holder.start?.visibility = View.VISIBLE
            holder.stop?.visibility = View.GONE
        }
        if (info.total <= 0 || info.finished < 0) {
            holder.percent?.text = null
            holder.progressBar?.isIndeterminate = true
        } else {
            holder.percent?.text = info.finished.toString() + "/" + info.total
            holder.progressBar?.isIndeterminate = false
            holder.progressBar?.max = info.total
            holder.progressBar?.progress = info.finished
        }
        var speed = info.speed
        if (speed < 0) {
            speed = 0
        }
        holder.speed?.text = FileUtils.humanReadableByteCount(speed, false) + "/S"
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class DownloadLabelHolder(
        itemView: View,
    ) : RecyclerView.ViewHolder(itemView),
        View.OnTouchListener {
        val label: TextView = ViewUtils.`$$`(itemView, R.id.tv_key) as TextView
        val option: ImageView = ViewUtils.`$$`(itemView, R.id.iv_option) as ImageView

        init {
            option.setOnTouchListener(this)
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (mLabelItemTouchHelper != null && event.action == MotionEvent.ACTION_DOWN) {
                mLabelItemTouchHelper!!.startDrag(this)
            }
            return false
        }
    }

    private inner class DownloadLabelAdapter(private val mInflater: LayoutInflater) : RecyclerView.Adapter<DownloadLabelHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DownloadLabelHolder {
            val holder = DownloadLabelHolder(mInflater.inflate(R.layout.item_drawer_list, parent, false))
            holder.itemView.setOnClickListener {
                val index = holder.bindingAdapterPosition
                val label1: String? = if (index == 0) {
                    null
                } else {
                    mLabels[index]
                }
                if (!ObjectUtils.equal(label1, mLabel)) {
                    mLabel = label1
                    updateForLabel()
                    updateView()
                    closeDrawer(GravityCompat.END)
                }
            }
            holder.itemView.setOnLongClickListener {
                val index = holder.bindingAdapterPosition
                if (index >= LABEL_OFFSET) {
                    val popupMenu = PopupMenu(requireContext(), holder.option)
                    popupMenu.inflate(R.menu.download_label_option)
                    popupMenu.show()
                    popupMenu.setOnMenuItemClickListener(
                        object : PopupMenu.OnMenuItemClickListener {
                            override fun onMenuItemClick(item: MenuItem): Boolean {
                                val label = mLabels[index]
                                when (item.itemId) {
                                    R.id.menu_label_rename -> {
                                        val builder = EditTextDialogBuilder(
                                            requireContext(),
                                            label,
                                            getString(R.string.download_labels),
                                        )
                                        builder.setTitle(R.string.rename_label_title)
                                        builder.setPositiveButton(android.R.string.ok, null)
                                        val dialog = builder.show()
                                        RenameLabelDialogHelper(builder, dialog, label)
                                        return true
                                    }
                                    R.id.menu_label_remove -> {
                                        AlertDialog.Builder(requireContext())
                                            .setTitle(R.string.delete_label_title)
                                            .setMessage(getString(R.string.delete_label_message, label))
                                            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                                                // DownloadManager Actions
                                                DownloadManager.deleteLabel(label)
                                                mLabels.removeAt(index)
                                                notifyItemRemoved(index)
                                            }
                                            .setNegativeButton(android.R.string.cancel, null)
                                            .show()
                                        return true
                                    }
                                }
                                return false
                            }
                        },
                    )
                }
                return@setOnLongClickListener true
            }
            return holder
        }

        @SuppressLint("SetTextI18n")
        override fun onBindViewHolder(holder: DownloadLabelHolder, position: Int) {
            val index = holder.bindingAdapterPosition
            val label = mLabels[index]
            val list = when (position) {
                0 -> {
                    DownloadManager.allDownloadInfoList
                }
                1 -> {
                    DownloadManager.defaultDownloadInfoList
                }
                else -> {
                    DownloadManager.getLabelDownloadInfoList(label)
                }
            }
            if (list != null) {
                holder.label.text = label + " [" + list.size + "]"
            } else {
                holder.label.text = label
            }
            if (position < LABEL_OFFSET) {
                holder.option.visibility = View.GONE
            } else {
                holder.option.visibility = View.VISIBLE
            }
        }

        override fun getItemId(position: Int): Long = (if (position < LABEL_OFFSET) position else mLabels[position].hashCode()).toLong()

        override fun getItemCount(): Int = mLabels.size
    }

    private inner class DeleteRangeDialogHelper(
        private val mDownloadInfoList: List<DownloadInfo>,
        private val mGidList: LongList,
        private val mBuilder: CheckBoxDialogBuilder,
    ) : DialogInterface.OnClickListener {
        override fun onClick(dialog: DialogInterface, which: Int) {
            if (which != DialogInterface.BUTTON_POSITIVE) {
                return
            }

            // Cancel check mode
            if (mRecyclerView != null) {
                mRecyclerView!!.outOfCustomChoiceMode()
            }

            // Delete
            // DownloadManager Actions
            DownloadManager.deleteRangeDownload(mGidList)

            // Delete image files
            val checked = mBuilder.isChecked
            Settings.putRemoveImageFiles(checked)
            if (checked) {
                val files = arrayOfNulls<UniFile>(mDownloadInfoList.size)
                for ((i, info) in mDownloadInfoList.withIndex()) {
                    // Put file
                    files[i] = SpiderDen.getGalleryDownloadDir(info.gid)
                    // DB Actions
                    DownloadManager.removeDownloadDirname(info.gid)
                }
                // Other Actions
                lifecycleScope.launchIO {
                    runCatching {
                        files.forEach { it?.delete() }
                    }
                }
            }
        }
    }

    private inner class MoveDialogHelper(
        private val mLabels: Array<String>,
        private val mDownloadInfoList: List<DownloadInfo>,
    ) : DialogInterface.OnClickListener {
        @SuppressLint("NotifyDataSetChanged")
        override fun onClick(dialog: DialogInterface, which: Int) {
            // Cancel check mode
            context ?: return
            if (null != mRecyclerView) {
                mRecyclerView!!.outOfCustomChoiceMode()
            }
            val label: String? = if (which == 0) {
                null
            } else {
                mLabels[which]
            }
            // DownloadManager Actions
            DownloadManager.changeLabel(mDownloadInfoList, label)
            mLabelAdapter?.notifyDataSetChanged()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class DownloadHolder(itemView: View) :
        RecyclerView.ViewHolder(itemView),
        View.OnClickListener,
        View.OnTouchListener {
        val thumb: LoadImageView = itemView.findViewById(R.id.thumb)
        val title: TextView = itemView.findViewById(R.id.title)
        val uploader: TextView? = itemView.findViewById(R.id.uploader)
        val rating: SimpleRatingView = itemView.findViewById(R.id.rating)
        val category: TextView = itemView.findViewById(R.id.category)
        val start: View? = itemView.findViewById(R.id.start)
        val stop: View? = itemView.findViewById(R.id.stop)
        val move: View? = itemView.findViewById(R.id.move)
        val state: TextView? = itemView.findViewById(R.id.state)
        val progressBar: ProgressBar? = itemView.findViewById(R.id.progress_bar)
        val percent: TextView? = itemView.findViewById(R.id.percent)
        val speed: TextView? = itemView.findViewById(R.id.speed)
        val pages: TextView? = itemView.findViewById(R.id.pages)
        val simpleLanguage: TextView? = itemView.findViewById(R.id.simple_language)
        val star: ImageView? = itemView.findViewById(R.id.star)

        init {
            // TODO cancel on click listener when select items
            thumb.setOnClickListener(this)
            star?.setOnClickListener(this)
            start?.setOnClickListener(this)
            stop?.setOnClickListener(this)
            move?.setOnTouchListener(this)
        }

        override fun onClick(v: View) {
            val context = context
            val activity: Activity? = mainActivity
            val recyclerView = mRecyclerView
            if (null == context || null == activity || null == recyclerView || recyclerView.isInCustomChoice) {
                return
            }
            val index = recyclerView.getChildAdapterPosition(itemView)
            if (isFolderLevel()) {
                if (thumb === v && index in authorFolders.indices) {
                    if (gridMode) {
                        openAuthorFolder(authorFolders[index])
                    } else {
                        val cover = authorFolders[index].cover
                        val args = Bundle()
                        args.putString(
                            GalleryDetailScene.KEY_ACTION,
                            GalleryDetailScene.ACTION_GALLERY_INFO,
                        )
                        args.putParcelable(GalleryDetailScene.KEY_GALLERY_INFO, cover)
                        val announcer = Announcer(GalleryDetailScene::class.java).setArgs(args)
                        announcer.setTranHelper(EnterGalleryDetailTransaction(thumb))
                        startScene(announcer)
                    }
                }
                return
            }
            val list = mList ?: return
            val size = list.size
            if (index < 0 || index >= size) {
                return
            }
            if (star === v) {
                val info = list[index]
                lifecycleScope.launchUI {
                    val next = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.hippo.ehviewer.tags.AuthorIndex.toggleStar(context.applicationContext, info.gid)
                    }
                    bindStar(star, next)
                    if (starredOnly) {
                        updateForLabel()
                        updateView()
                    }
                }
            } else if (thumb === v) {
                val args = Bundle()
                args.putString(
                    GalleryDetailScene.KEY_ACTION,
                    GalleryDetailScene.ACTION_GALLERY_INFO,
                )
                args.putParcelable(GalleryDetailScene.KEY_GALLERY_INFO, list[index])
                val announcer = Announcer(GalleryDetailScene::class.java).setArgs(args)
                announcer.setTranHelper(EnterGalleryDetailTransaction(thumb))
                startScene(announcer)
            } else if (start === v) {
                val intent = Intent(activity, DownloadService::class.java)
                intent.action = DownloadService.ACTION_START
                intent.putExtra(DownloadService.KEY_GALLERY_INFO, list[index])
                ContextCompat.startForegroundService(activity, intent)
            } else if (stop === v) {
                // DownloadManager Actions
                DownloadManager.stopDownload(list[index].gid)
            }
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (mItemTouchHelper != null && event.action == MotionEvent.ACTION_DOWN) {
                mItemTouchHelper!!.startDrag(this)
            }
            return false
        }
    }

    private fun bindStar(starView: ImageView?, starred: Boolean) {
        starView ?: return
        starView.setImageResource(if (starred) R.drawable.v_star_x16 else R.drawable.v_star_outline_x16)
        if (starred) {
            starView.setColorFilter(android.graphics.Color.parseColor("#FFFFD54F"))
        } else {
            starView.clearColorFilter()
        }
    }

    private fun bindGridCategory(categoryView: TextView, category: Int) {
        categoryView.text = null
        val color = EhUtils.getCategoryColor(category)
        val drawable = categoryView.background
        if (drawable !is com.hippo.drawable.TriangleDrawable) {
            categoryView.background = com.hippo.drawable.TriangleDrawable(color)
        } else {
            drawable.setColor(color)
        }
    }

    private inner class DownloadAdapter : RecyclerView.Adapter<DownloadHolder>() {
        private val mInflater: LayoutInflater = layoutInflater
        private val mListThumbWidth: Int
        private val mListThumbHeight: Int

        init {
            @SuppressLint("InflateParams")
            val calculator =
                mInflater.inflate(R.layout.item_gallery_list_thumb_height, null)
            ViewUtils.measureView(calculator, 1024, ViewGroup.LayoutParams.WRAP_CONTENT)
            mListThumbHeight = calculator.measuredHeight
            mListThumbWidth = mListThumbHeight * 2 / 3
        }

        override fun getItemId(position: Int): Long = if (isFolderLevel()) {
            if (position in authorFolders.indices) authorFolders[position].authorKey.hashCode().toLong() else 0L
        } else if (mList == null || position < 0 || position >= mList!!.size) {
            0
        } else {
            mList!![position].gid
        }

        override fun getItemViewType(position: Int): Int = if (gridMode) TYPE_GRID else TYPE_LIST

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DownloadHolder {
            val layoutId = if (viewType == TYPE_GRID) R.layout.item_gallery_grid else R.layout.item_download
            val holder = DownloadHolder(mInflater.inflate(layoutId, parent, false))
            if (viewType == TYPE_GRID) {
                val columnWidth = Settings.thumbSize
                val textSize = (columnWidth / 14).toFloat()
                val lp = holder.category.layoutParams
                lp.width = columnWidth / 5
                lp.height = (lp.width * 0.75).toInt()
                holder.category.layoutParams = lp
                holder.simpleLanguage?.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSize)
                holder.pages?.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSize)
                holder.title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSize)
                holder.title.maxLines = 2
            } else {
                val lp = holder.thumb.layoutParams
                lp.width = mListThumbWidth
                lp.height = mListThumbHeight
                holder.thumb.layoutParams = lp
            }
            return holder
        }

        override fun onBindViewHolder(holder: DownloadHolder, position: Int) {
            val isGrid = holder.itemViewType == TYPE_GRID
            if (isFolderLevel()) {
                holder.star?.visibility = View.GONE
                val idx = holder.bindingAdapterPosition
                if (idx !in authorFolders.indices) return
                val folder = authorFolders[idx]
                val cover = folder.cover
                (holder.thumb as? com.hippo.ehviewer.widget.TileThumb)?.setThumbSize(cover.thumbWidth, cover.thumbHeight)
                cover.thumb?.let {
                    holder.thumb.load(
                        getThumbKey(cover.gid),
                        encodeMagicRequest(cover),
                        hardware = false,
                    )
                }
                if (isGrid) {
                    holder.title.text = folder.displayName
                    holder.title.visibility = View.VISIBLE
                    holder.rating.rating = cover.rating
                    holder.rating.visibility = View.VISIBLE
                    holder.pages?.text = "${folder.galleries.size}"
                    holder.pages?.visibility = View.VISIBLE
                    holder.simpleLanguage?.text = null
                    bindGridCategory(holder.category, cover.category)
                } else {
                    holder.title.text = "${folder.displayName} | ${EhUtils.getSuitableTitle(cover)}"
                    holder.uploader?.text = getString(R.string.download_author_folder_summary, folder.galleries.size, folder.totalOpens)
                    holder.rating.rating = cover.rating
                    val badgeMode = Settings.authorBadgeMode
                    bindState(holder, cover, "")
                    holder.state?.visibility = View.GONE
                    holder.start?.visibility = View.GONE
                    holder.stop?.visibility = View.GONE
                    holder.move?.visibility = View.GONE
                    when (badgeMode) {
                        0 -> {
                            holder.category.visibility = View.VISIBLE
                            holder.category.text = getString(R.string.author_badge_count_fmt, folder.galleries.size)
                            holder.category.setBackgroundColor(EhUtils.getCategoryColor(cover.category))
                        }
                        1 -> {
                            holder.category.visibility = View.VISIBLE
                            holder.category.text = getString(R.string.author_badge_opens_fmt, folder.totalOpens)
                            holder.category.setBackgroundColor(EhUtils.getCategoryColor(cover.category))
                        }
                        2 -> {
                            holder.category.visibility = View.VISIBLE
                            val rated = folder.galleries.filter { it.rating >= 0f }
                            holder.category.text = if (rated.isNotEmpty()) {
                                String.format(java.util.Locale.US, "★%.1f", rated.sumOf { it.rating.toDouble() } / rated.size)
                            } else {
                                "-"
                            }
                            holder.category.setBackgroundColor(EhUtils.getCategoryColor(cover.category))
                        }
                        3 -> {
                            holder.category.visibility = View.VISIBLE
                            holder.category.text = EhUtils.getCategory(cover.category)
                            holder.category.setBackgroundColor(EhUtils.getCategoryColor(cover.category))
                        }
                        else -> holder.category.visibility = View.GONE
                    }
                }
                ViewCompat.setTransitionName(
                    holder.thumb,
                    TransitionNameFactory.getThumbTransitionName(cover.gid),
                )
                holder.itemView.setOnClickListener {
                    openAuthorFolder(folder)
                }
                holder.itemView.setOnLongClickListener(null)
                return
            }
            if (mList == null) {
                return
            }
            val info = mList!![holder.bindingAdapterPosition]
            holder.star?.visibility = View.VISIBLE
            bindStar(holder.star, com.hippo.ehviewer.tags.AuthorIndex.isStarred(info.gid))
            (holder.thumb as? com.hippo.ehviewer.widget.TileThumb)?.setThumbSize(info.thumbWidth, info.thumbHeight)
            info.thumb?.let {
                holder.thumb.load(
                    getThumbKey(info.gid),
                    encodeMagicRequest(info),
                    hardware = false,
                )
            }
            holder.title.text = EhUtils.getSuitableTitle(info)
            val opens = com.hippo.ehviewer.tags.AuthorIndex.openCount(info.gid)
            val uploader = info.uploader
            holder.uploader?.text = if (uploader.isNullOrBlank()) {
                getString(R.string.download_opens_only, opens)
            } else {
                getString(R.string.download_uploader_opens, uploader, opens)
            }
            holder.rating.rating = info.rating
            if (isGrid) {
                holder.title.visibility = View.VISIBLE
                holder.rating.visibility = View.VISIBLE
                holder.pages?.text = if (info.pages > 0) "${info.pages}P" else null
                holder.pages?.visibility = if (info.pages > 0) View.VISIBLE else View.GONE
                holder.simpleLanguage?.text = info.simpleLanguage
                bindGridCategory(holder.category, info.category)
            } else {
                val category = holder.category
                val newCategoryText = EhUtils.getCategory(info.category)
                if (!newCategoryText.contentEquals(category.text)) {
                    category.text = newCategoryText
                    category.setBackgroundColor(EhUtils.getCategoryColor(info.category))
                }
                bindForState(holder, info)
            }

            // Update transition name
            ViewCompat.setTransitionName(
                holder.thumb,
                TransitionNameFactory.getThumbTransitionName(info.gid),
            )
            holder.itemView.setOnClickListener {
                if (mainActivity != null && mRecyclerView != null && mList != null) {
                    val index = holder.bindingAdapterPosition
                    if (mRecyclerView!!.isInCustomChoice) {
                        if (index != RecyclerView.NO_POSITION) {
                            mRecyclerView!!.toggleItemChecked(index)
                        }
                    } else {
                        if (index in 0 until mList!!.size) {
                            val intent = Intent(mainActivity!!, GalleryActivity::class.java)
                            intent.action = GalleryActivity.ACTION_EH
                            intent.putExtra(GalleryActivity.KEY_GALLERY_INFO, mList!![index])
                            startActivity(intent)
                        }
                    }
                }
            }
            holder.itemView.setOnLongClickListener {
                val index = holder.bindingAdapterPosition
                if (mRecyclerView != null && index != RecyclerView.NO_POSITION) {
                    if (!mRecyclerView!!.isInCustomChoice) {
                        mRecyclerView!!.intoCustomChoiceMode()
                    }
                    mRecyclerView!!.toggleItemChecked(index)
                    return@setOnLongClickListener true
                }
                return@setOnLongClickListener false
            }
        }

        override fun onBindViewHolder(
            holder: DownloadHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (payloads.any { it == PAYLOAD_STATE } && !isFolderLevel()) {
                mList?.let { if (position in it.indices) bindForState(holder, it[position]) }
            } else {
                super.onBindViewHolder(holder, position, payloads)
            }
        }

        override fun getItemCount(): Int = if (isFolderLevel()) {
            authorFolders.size
        } else if (mList == null) {
            0
        } else {
            mList!!.size
        }
    }

    private inner class DownloadChoiceListener : CustomChoiceListener {
        override fun onIntoCustomChoice(view: EasyRecyclerView) {
            if (mFabLayout != null) {
                mFabLayout!!.isExpanded = true
            }
            // Lock drawer
            setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
            setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.END)
        }

        override fun onOutOfCustomChoice(view: EasyRecyclerView) {
            if (mFabLayout != null) {
                mFabLayout!!.isExpanded = false
            }
            // Unlock drawer
            setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.START)
            setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.END)
        }

        override fun onItemCheckedStateChanged(
            view: EasyRecyclerView,
            position: Int,
            id: Long,
            checked: Boolean,
        ) {
            if (view.checkedItemCount == 0) {
                view.outOfCustomChoiceMode()
            }
        }
    }

    private inner class RenameLabelDialogHelper(
        private val mBuilder: EditTextDialogBuilder,
        private val mDialog: AlertDialog,
        private val mOriginalLabel: String?,
    ) : View.OnClickListener {
        init {
            val button: Button = mDialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.setOnClickListener(this)
        }

        @SuppressLint("NotifyDataSetChanged")
        override fun onClick(v: View) {
            context ?: return
            val text = mBuilder.text
            if (TextUtils.isEmpty(text)) {
                mBuilder.setError(getString(R.string.label_text_is_empty))
            } else if (getString(R.string.download_all) == text || getString(R.string.default_download_label_name) == text) {
                mBuilder.setError(getString(R.string.label_text_is_invalid))
            } else if (DownloadManager.containLabel(text)) {
                mBuilder.setError(getString(R.string.label_text_exist))
            } else {
                mBuilder.setError(null)
                mDialog.dismiss()
                // DownloadManager Actions
                DownloadManager.renameLabel(mOriginalLabel!!, text)
                if (mLabelAdapter != null) {
                    initLabels()
                    mLabelAdapter!!.notifyDataSetChanged()
                }
            }
        }
    }

    private inner class NewLabelDialogHelper(
        private val mBuilder: EditTextDialogBuilder,
        private val mDialog: AlertDialog,
    ) : View.OnClickListener {
        init {
            val button: Button = mDialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.setOnClickListener(this)
        }

        override fun onClick(v: View) {
            context ?: return
            val text = mBuilder.text
            if (TextUtils.isEmpty(text)) {
                mBuilder.setError(getString(R.string.label_text_is_empty))
            } else if (getString(R.string.download_all) == text || getString(R.string.default_download_label_name) == text) {
                mBuilder.setError(getString(R.string.label_text_is_invalid))
            } else if (DownloadManager.containLabel(text)) {
                mBuilder.setError(getString(R.string.label_text_exist))
            } else {
                mBuilder.setError(null)
                mDialog.dismiss()
                // DownloadManager Actions
                DownloadManager.addLabel(text)
                initLabels()
                mLabelAdapter?.notifyItemInserted(mLabels.size - 1)
            }
        }
    }

    private inner class DownloadLabelItemTouchHelperCallback : ItemTouchHelper.Callback() {
        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
        ): Int {
            val position = viewHolder.bindingAdapterPosition
            return if (position < LABEL_OFFSET) {
                makeMovementFlags(0, 0)
            } else {
                makeMovementFlags(
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN,
                    0,
                )
            }
        }

        override fun isLongPressDragEnabled(): Boolean = false

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            val fromPosition = viewHolder.bindingAdapterPosition
            val toPosition = target.bindingAdapterPosition
            if (fromPosition == toPosition || toPosition < LABEL_OFFSET) {
                return false
            }
            // DownloadManager Actions
            DownloadManager.moveLabel(fromPosition - LABEL_OFFSET, toPosition - LABEL_OFFSET)
            val item = mLabels.removeAt(fromPosition)
            mLabels.add(toPosition, item)
            mLabelAdapter?.notifyItemMoved(fromPosition, toPosition)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
    }

    private inner class DownloadItemTouchHelperCallback : ItemTouchHelper.Callback() {
        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
        ): Int = makeMovementFlags(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0,
        )

        override fun isLongPressDragEnabled(): Boolean = false

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            val fromPosition = viewHolder.bindingAdapterPosition
            val toPosition = target.bindingAdapterPosition
            if (fromPosition == toPosition) {
                return false
            }
            // DownloadManager Actions
            when (mLabel) {
                null -> {
                    DownloadManager.moveDownload(fromPosition, toPosition)
                }
                getString(R.string.default_download_label_name) -> {
                    DownloadManager.moveDownload(null, fromPosition, toPosition)
                }
                else -> {
                    DownloadManager.moveDownload(mLabel, fromPosition, toPosition)
                }
            }
            mAdapter?.notifyItemMoved(fromPosition, toPosition)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
    }

    companion object {
        const val KEY_GID = "gid"
        const val KEY_ACTION = "action"
        const val ACTION_CLEAR_DOWNLOAD_SERVICE = "clear_download_service"
        private val PATTERN_NAME = Regex("^(?:\\([^\\[\\]()]+\\))?\\s*(?:\\[[^\\[\\]]+])?\\s*(.+)")
        private const val KEY_LABEL = "label"
        private const val KEY_AUTHOR_VIEW = "author_view"
        private const val KEY_SELECTED_AUTHOR = "selected_author"
        private const val KEY_SELECTED_AUTHOR_TITLE = "selected_author_title"
        private const val KEY_PARODY_VIEW = "parody_view"
        private const val KEY_SELECTED_PARODY = "selected_parody"
        private const val KEY_SELECTED_PARODY_TITLE = "selected_parody_title"
        private const val KEY_CHARACTER_VIEW = "character_view"
        private const val KEY_SELECTED_CHARACTER = "selected_character"
        private const val KEY_SELECTED_CHARACTER_TITLE = "selected_character_title"
        private const val KEY_UPLOADER_VIEW = "uploader_view"
        private const val KEY_SELECTED_UPLOADER = "selected_uploader"
        private const val KEY_SELECTED_UPLOADER_TITLE = "selected_uploader_title"
        private const val KEY_STARRED_ONLY = "starred_only"
        private const val KEY_FOLLOWED_ONLY = "followed_only"
        private const val KEY_TYPE_FILTER = "type_filter"
        private const val KEY_AUTHOR_SCROLL_STATE = "author_scroll_state"
        private const val KEY_SUB_SCROLL_STATE = "sub_scroll_state"
        private const val LABEL_OFFSET = 2
        private const val PAYLOAD_STATE = 0
        private const val TYPE_LIST = 0
        private const val TYPE_GRID = 1

        private fun compareAuthor(o1: DownloadInfo, o2: DownloadInfo, title1: String, title2: String, descending: Boolean): Int {
            val a1 = com.hippo.ehviewer.tags.AuthorIndex.authorKey(o1)
            val a2 = com.hippo.ehviewer.tags.AuthorIndex.authorKey(o2)
            val cmp = when {
                a1.isEmpty() && a2.isEmpty() -> 0
                a1.isEmpty() -> 1
                a2.isEmpty() -> -1
                descending -> a2.compareTo(a1, true)
                else -> a1.compareTo(a2, true)
            }
            return if (cmp != 0) cmp else title1.compareTo(title2, true)
        }

        private fun compareOpenCount(o1: DownloadInfo, o2: DownloadInfo, title1: String, title2: String, descending: Boolean): Int {
            val c1 = com.hippo.ehviewer.tags.AuthorIndex.openCount(o1.gid)
            val c2 = com.hippo.ehviewer.tags.AuthorIndex.openCount(o2.gid)
            val cmp = if (descending) c2.compareTo(c1) else c1.compareTo(c2)
            if (cmp != 0) return cmp
            val timeCmp = if (descending) o2.time.compareTo(o1.time) else o1.time.compareTo(o2.time)
            return if (timeCmp != 0) timeCmp else title1.compareTo(title2, true)
        }

        private fun getName(title: String): String {
            val matcher = PATTERN_NAME.find(title) ?: return title
            return matcher.groupValues[1].trim { it <= ' ' }
        }
    }
}
