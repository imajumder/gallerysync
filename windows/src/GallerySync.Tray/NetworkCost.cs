using Windows.Networking.Connectivity;

namespace GallerySync.Tray;

/// <summary>
/// Windows' own answer to "am I on a metered link?" - a hotspot or a mobile
/// broadband adapter says yes, home Wi-Fi says no. Used to hold automatic syncs
/// when the user asked for that; never a reason to fail a manual one.
/// </summary>
internal static class NetworkCost
{
    public static bool IsMetered()
    {
        try
        {
            var profile = NetworkInformation.GetInternetConnectionProfile();
            if (profile is null) return false;

            var cost = profile.GetConnectionCost();
            return cost.NetworkCostType != NetworkCostType.Unrestricted;
        }
        catch (Exception)
        {
            // No profile, or a platform without the API: assume unmetered rather
            // than pausing syncs for a reason we cannot prove.
            return false;
        }
    }
}
