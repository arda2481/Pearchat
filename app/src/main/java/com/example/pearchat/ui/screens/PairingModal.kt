package com.example.pearchat.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.pearchat.ui.theme.PearCallRed
import com.example.pearchat.ui.theme.PearDarkGreen
import com.example.pearchat.ui.theme.PearSurfaceVariantLight
import com.example.pearchat.ui.theme.PearTextPrimary
import com.example.pearchat.ui.theme.PearTextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingModal(
    activeInviteCode: String?,
    pairingError: String?,
    onGenerateCode: () -> Unit,
    onCancelCode: () -> Unit,
    onSubmitCode: (code: String, optionalName: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Kod Oluştur, 1 = Kod Gir
    var enteredCode by remember { mutableStateOf("") }
    var contactLabel by remember { mutableStateOf("") }
    var copiedFeedback by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color.White,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Yakınını Ekle",
                style = MaterialTheme.typography.titleLarge,
                color = PearTextPrimary
            )

            Text(
                text = "Tek seferlik 8 haneli davet koduyla telefonları birbirine bağlayın.",
                style = MaterialTheme.typography.bodyMedium,
                color = PearTextSecondary
            )

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("pairing_tab_create")
                ) {
                    Text("Davet Kodu Oluştur", fontWeight = FontWeight.SemiBold)
                }
                SegmentedButton(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("pairing_tab_enter")
                ) {
                    Text("Davet Kodu Gir", fontWeight = FontWeight.SemiBold)
                }
            }

            if (selectedTab == 0) {
                if (activeInviteCode == null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = PearSurfaceVariantLight
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.QrCode2,
                                contentDescription = null,
                                tint = PearDarkGreen,
                                modifier = Modifier.size(44.dp)
                            )
                            Text(
                                text = "Oluşturduğunuz kodu eklemek istediğiniz kişiye WhatsApp veya SMS ile gönderebilirsiniz.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = PearTextSecondary,
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    Button(
                        onClick = {
                            copiedFeedback = false
                            onGenerateCode()
                        },
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = PearDarkGreen),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .testTag("create_invite_button")
                    ) {
                        Text("Davet Kodu Oluştur", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(PearSurfaceVariantLight, RoundedCornerShape(20.dp))
                            .border(1.5.dp, PearDarkGreen.copy(alpha = 0.25f), RoundedCornerShape(20.dp))
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Davet Kodunuz",
                            style = MaterialTheme.typography.labelLarge,
                            color = PearTextSecondary
                        )
                        Text(
                            text = activeInviteCode,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 3.sp,
                            color = PearDarkGreen,
                            modifier = Modifier.testTag("active_invite_code_text")
                        )
                        Text(
                            text = "Karşı taraf uygulamayı açıp \"Davet Kodu Gir\" ekranına bu kodu yazdığında otomatik olarak bağlanırsınız.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = PearTextSecondary,
                            textAlign = TextAlign.Center
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    clipboard.setText(AnnotatedString(activeInviteCode))
                                    copiedFeedback = true
                                },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = PearDarkGreen),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("copy_invite_button")
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (copiedFeedback) "Kopyalandı" else "Kodu Kopyala")
                            }

                            OutlinedButton(
                                onClick = onCancelCode,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("cancel_invite_button")
                            ) {
                                Text("İptal")
                            }
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = enteredCode,
                    onValueChange = { input ->
                        val cleaned = input.uppercase().filter { it.isLetterOrDigit() || it == '-' }.take(9)
                        enteredCode = cleaned
                    },
                    label = { Text("8 Haneli Davet Kodu") },
                    placeholder = { Text("Örn. AB34-CD78") },
                    leadingIcon = {
                        Icon(Icons.Default.Key, contentDescription = null, tint = PearDarkGreen)
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PearDarkGreen,
                        focusedLabelColor = PearDarkGreen,
                        cursorColor = PearDarkGreen
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("enter_invite_code_input")
                )

                OutlinedTextField(
                    value = contactLabel,
                    onValueChange = { contactLabel = it },
                    label = { Text("Kişi Adı (İsteğe Bağlı)") },
                    placeholder = { Text("Örn. Annem, Mehmet") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PearDarkGreen,
                        focusedLabelColor = PearDarkGreen,
                        cursorColor = PearDarkGreen
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("enter_contact_name_input")
                )

                if (!pairingError.isNullOrBlank()) {
                    Text(
                        text = pairingError,
                        color = PearCallRed,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("pairing_error_text")
                    )
                }

                Button(
                    onClick = { onSubmitCode(enteredCode, contactLabel) },
                    enabled = enteredCode.count { it.isLetterOrDigit() } == 8,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = PearDarkGreen),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .testTag("accept_invite_button")
                ) {
                    Text("Bağlan ve Kaydet", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }

            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.End)
                    .height(48.dp)
                    .testTag("close_pairing_modal_button")
            ) {
                Text("Kapat", color = PearTextSecondary)
            }
        }
    }
}
