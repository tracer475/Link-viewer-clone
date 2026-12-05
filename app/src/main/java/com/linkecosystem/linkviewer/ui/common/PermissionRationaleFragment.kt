package com.linkecosystem.linkviewer.ui.common

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.linkecosystem.linkviewer.databinding.FragmentPermissionRationaleBinding

/**
 * Clear rationale screen (dark/orange Link Ecosystem design) shown before the
 * storage permission prompt. On API 33+ the app does not hard-request broad
 * storage; the primary action there is "Continue", with full file access
 * offered later from Global Settings.
 */
class PermissionRationaleFragment : Fragment() {

    private var _binding: FragmentPermissionRationaleBinding? = null
    private val binding get() = _binding!!

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                findNavController().popBackStack()
            }
        }

    private val openDocumentLauncher =
        registerForActivityResult(
            object : ActivityResultContracts.OpenDocument() {
                override fun createIntent(context: Context, input: Array<String>): Intent {
                    return super.createIntent(context, input).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
            }
        ) { uri ->
            if (uri != null) {
                runCatching {
                    requireContext().contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                com.linkecosystem.linkviewer.ui.reader.ReaderActivity.launch(requireContext(), uri.toString())
                findNavController().popBackStack()
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPermissionRationaleBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // adBannerContainer was removed from layout

        binding.grantButton.text = if (Build.VERSION.SDK_INT >= 33)
            requireContext().getString(android.R.string.ok) else
            requireContext().getString(com.linkecosystem.linkviewer.R.string.permission_grant)

        binding.grantButton.setOnClickListener {
            if (Build.VERSION.SDK_INT <= 32) {
                permissionLauncher.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            } else {
                findNavController().popBackStack()
            }
        }

        binding.openPickerButton.setOnClickListener {
            openDocumentLauncher.launch(arrayOf("application/pdf"))
        }

        binding.goSettingsButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", requireContext().packageName, null)))
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
