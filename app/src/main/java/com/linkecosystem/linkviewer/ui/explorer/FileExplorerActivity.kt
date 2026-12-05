package com.linkecosystem.linkviewer.ui.explorer

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.linkecosystem.linkviewer.R
import com.linkecosystem.linkviewer.ads.Ads
import com.linkecosystem.linkviewer.databinding.ActivityFileExplorerBinding
import com.linkecosystem.linkviewer.ui.library.SortKey
import com.linkecosystem.linkviewer.ui.reader.ReaderActivity
import kotlinx.coroutines.launch

class FileExplorerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFileExplorerBinding
    private val viewModel: FileExplorerViewModel by viewModels { FileExplorerViewModel.Factory }
    private lateinit var adapter: FileExplorerAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFileExplorerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Ads.attach(binding.adBannerContainer.adBanner)

        setupRecyclerView()
        setupInteractions()

        // Browser FAB setup
        val prefs = com.linkecosystem.linkviewer.ui.browser.BrowserPrefs(this)
        binding.fabBrowser.visibility = if (prefs.showFab) android.view.View.VISIBLE else android.view.View.GONE
        binding.fabBrowser.setOnClickListener {
            com.linkecosystem.linkviewer.ui.browser.BrowserDialogFragment.open(this)
        }
        observeState()
        checkPermissions()
    }
    
    override fun onResume() {
        super.onResume()
        // Reload directory in case permissions were just granted
        viewModel.refreshCurrentDirectory()
        
        // If storage is now granted, we can ask for notifications
        if (permissionRequested) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                if (android.os.Environment.isExternalStorageManager()) {
                    checkNotificationPermission()
                }
            } else {
                if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    checkNotificationPermission()
                }
            }
        }
    }

    private var permissionRequested = false

    private fun checkPermissions() {
        if (permissionRequested) return
        permissionRequested = true

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            if (!android.os.Environment.isExternalStorageManager()) {
                try {
                    val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    intent.data = android.net.Uri.parse("package:$packageName")
                    startActivity(intent)
                } catch (e: Exception) {
                    val intent = Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    startActivity(intent)
                }
                return // Wait for result before asking notifications
            }
        } else {
            // For older Android versions
            if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 100)
                return
            }
        }
        
        checkNotificationPermission()
    }

    private var notificationPermissionRequested = false

    private fun checkNotificationPermission() {
        if (notificationPermissionRequested) return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notificationPermissionRequested = true
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun setupRecyclerView() {
        adapter = FileExplorerAdapter(
            onFolderClick = { folder -> viewModel.navigateTo(folder) },
            onFileClick = { file -> viewModel.toggleSelection(file) }
        )
        binding.explorerRecycler.layoutManager = LinearLayoutManager(this)
        binding.explorerRecycler.adapter = adapter
    }

    private fun setupInteractions() {
        binding.btnBack.setOnClickListener {
            if (!viewModel.navigateUp()) {
                finish()
            }
        }

        binding.btnSearch.setOnClickListener {
            binding.searchContainer.isVisible = !binding.searchContainer.isVisible
            if (binding.searchContainer.isVisible) {
                binding.searchEdit.requestFocus()
            } else {
                binding.searchEdit.setText("")
                binding.searchEdit.clearFocus()
            }
        }

        binding.searchEdit.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                viewModel.setSearchQuery(s?.toString().orEmpty())
            }
        })
        binding.searchEdit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                binding.searchEdit.clearFocus()
                true
            } else false
        }

        binding.sortButton.setOnClickListener { showSortDialog() }

        binding.btnOpenSelected.setOnClickListener {
            viewModel.uiState.value.selectedFile?.let { selected ->
                ReaderActivity.launch(this, selected.toString())
                finish()
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        adapter.selectedUri = state.selectedFile
                        adapter.submitList(state.items)
                        
                        // Breadcrumb display
                        binding.breadcrumbText.text = state.currentPathName
                        
                        binding.btnOpenSelected.isEnabled = state.selectedFile != null
                        binding.btnOpenSelected.alpha = if (state.selectedFile != null) 1.0f else 0.5f
                        
                        binding.emptyState.isVisible = state.items.isEmpty()
                    }
                }
            }
        }
    }
    
    private fun showSortDialog() {
        val options = arrayOf(
            getString(R.string.sort_name),
            getString(R.string.sort_date_modified),
            getString(R.string.sort_size)
        )
        val keys = listOf(SortKey.NAME, SortKey.DATE_MODIFIED, SortKey.SIZE)
        val currentIndex = keys.indexOf(viewModel.sortKey.value).coerceAtLeast(0)
        
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sort_by)
            .setSingleChoiceItems(options, currentIndex) { dialog, which ->
                viewModel.setSortKey(keys[which])
                dialog.dismiss()
            }
            .show()
    }

    override fun onBackPressed() {
        if (!viewModel.navigateUp()) {
            super.onBackPressed()
        }
    }
}
