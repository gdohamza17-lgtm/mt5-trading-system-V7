//+------------------------------------------------------------------+
//| BridgeFileIO.mqh                                                   |
//| Owner: MT5 EA                                                     |
//| All reads/writes go through here — no other file touches         |
//| FileOpen/FileWrite directly, so the atomic-write discipline is    |
//| enforced in ONE place.                                            |
//+------------------------------------------------------------------+
#property strict

//--- reads an entire file as UTF-8 text. ok=false on any failure
//--- (missing file, mid-write race, etc) — caller must treat that as
//--- "not ready yet", never as an empty/valid message.
string BridgeReadFileBinary(const string relPath, bool &ok)
{
   int handle = FileOpen(relPath, FILE_READ | FILE_BIN | FILE_COMMON | FILE_SHARE_READ);
   if(handle == INVALID_HANDLE) { ok = false; return ""; }

   long size = FileSize(handle);
   if(size <= 0)
   {
      FileClose(handle);
      ok = false;
      return "";
   }

   uchar buf[];
   ArrayResize(buf, (int)size);
   uint readBytes = FileReadArray(handle, buf, 0, (int)size);
   FileClose(handle);

   if((long)readBytes != size) { ok = false; return ""; }

   ok = true;
   return CharArrayToString(buf, 0, WHOLE_ARRAY, CP_UTF8);
}

//--- Write-to-temp-then-rename. This is the ONLY write path allowed in
//--- this EA — per the agreed requirement, no direct in-place writes for
//--- any per-event file (ack, position_event). MQL5 has no true atomic
//--- overwrite-if-exists rename, so this does delete-existing + move,
//--- which leaves a narrow gap; the Bridge Service's Python side already
//--- tolerates a transient read failure by retrying next poll (see
//--- file_ipc.py), so this is an accepted, documented tradeoff — NOT a
//--- silent one.
bool BridgeAtomicWrite(const string relPath, const string content)
{
   string tmpPath = relPath + ".tmp";

   int handle = FileOpen(tmpPath, FILE_WRITE | FILE_BIN | FILE_COMMON);
   if(handle == INVALID_HANDLE) return false;

   uchar buf[];
   int n = StringToCharArray(content, buf, 0, WHOLE_ARRAY, CP_UTF8);
   int writeLen = (n > 0) ? n - 1 : 0; // StringToCharArray appends a null terminator — exclude it for a byte-exact file
   FileWriteArray(handle, buf, 0, writeLen);
   FileClose(handle);

   if(FileIsExist(relPath, FILE_COMMON))
   {
      if(!FileDelete(relPath, FILE_COMMON))
      {
         Print("BridgeAtomicWrite: failed to delete existing ", relPath, " before rename");
         return false;
      }
   }

   if(!FileMove(tmpPath, FILE_COMMON, relPath, FILE_COMMON))
   {
      Print("BridgeAtomicWrite: FileMove failed for ", relPath);
      return false;
   }
   return true;
}

//--- deletes a file if present. Used to remove a processed inbox command
//--- IMMEDIATELY after reading it — before execution — per the explicit
//--- requirement to never allow duplicate processing of the same file.
//--- See BridgeExpert.mq5's known-tradeoff comment for what this implies
//--- if the EA crashes between delete and ack-write.
bool BridgeDeleteFile(const string relPath)
{
   if(!FileIsExist(relPath, FILE_COMMON)) return true;
   return FileDelete(relPath, FILE_COMMON);
}

bool BridgeFolderEnsure(const string relPath)
{
   if(FileIsExist(relPath, FILE_COMMON)) return true;
   return FolderCreate(relPath, FILE_COMMON);
}

//--- moves a file between two locations in the shared folder (used to move
//--- an inbox command into "processing" BEFORE execution — see the
//--- reliability fix in BridgeExpert.mq5's ProcessInboxCommands()).
bool BridgeMoveFile(const string fromRelPath, const string toRelPath)
{
   if(FileIsExist(toRelPath, FILE_COMMON))
   {
      if(!FileDelete(toRelPath, FILE_COMMON)) return false;
   }
   return FileMove(fromRelPath, FILE_COMMON, toRelPath, FILE_COMMON);
}
